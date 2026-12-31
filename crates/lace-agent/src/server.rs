//! The Agent Client Protocol side: sessions, options, and turns over one connection.
//!
//! Keys arrive with `authenticate` and stay in memory. They are never written, logged, or given to
//! a command.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, PoisonError};
use std::time::Duration;

use serde_json::{Value, json};
use tokio::sync::Mutex as AsyncMutex;
use tokio::task::JoinSet;
use tokio::time::timeout;
use tokio_util::sync::CancellationToken;

use crate::chat::{Message, Model, Part};
use crate::commands::{self, COMPACT};
use crate::http::{ApiError, Http, Reason};
use crate::place::Project;
use crate::rpc::{AgentError, INVALID, Incoming, METHOD_NOT_FOUND, Peer};
use crate::skills::{GUIDE, Skills};
use crate::store::{Choice, Store};
use crate::tools::{Front, Memory, Mode};
use crate::turn::{Limits, Turn};
use crate::wire::Service;

const AUTH_REQUIRED: i64 = -32000;
/// The only way to sign in: the app sends the keys.
const METHOD: &str = "key";
const LISTING: Duration = Duration::from_secs(30);

pub struct Server(Arc<Shared>);

struct Shared {
    peer: Peer,
    http: Http,
    store: Store,
    home: PathBuf,
    version: String,
    /// Whether the app can show a form.
    can_question: AtomicBool,
    /// Whether the app can show a website on this phone.
    can_browse: AtomicBool,
    offers: Mutex<Arc<Vec<Offer>>>,
    skills: Mutex<Arc<Skills>>,
    sessions: Mutex<HashMap<String, Arc<Session>>>,
}

/// A service with a key, and the models it gives this key.
struct Offer {
    name: String,
    service: Service,
    models: Vec<Model>,
    problem: Option<ApiError>,
}

struct Session {
    id: String,
    project: Project,
    choice: Mutex<Choice>,
    /// Set while a turn runs.
    turn: Mutex<Option<CancellationToken>>,
    talk: AsyncMutex<Talk>,
}

struct Talk {
    memory: Memory,
    history: Vec<Message>,
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(PoisonError::into_inner)
}

fn error(code: i64, message: impl Into<String>) -> AgentError {
    AgentError {
        code,
        message: message.into(),
    }
}

impl Server {
    pub fn new(peer: Peer, http: Http, version: &str, store: Store, home: PathBuf) -> Self {
        Self(Arc::new(Shared {
            peer,
            http,
            store,
            home,
            version: version.into(),
            can_question: AtomicBool::new(false),
            can_browse: AtomicBool::new(false),
            offers: Mutex::default(),
            skills: Mutex::default(),
            sessions: Mutex::default(),
        }))
    }

    pub fn receive(&self, incoming: Incoming) {
        let shared = self.0.clone();
        match incoming {
            // A turn is registered before the next message is read, so that a cancel finds it.
            Incoming::Request { id, method, params } if method == "session/prompt" => {
                match shared.begin(&params) {
                    Ok((session, parts, stopped)) => {
                        tokio::spawn(async move {
                            let result = shared.turn(&session, parts, &stopped).await;
                            *lock(&session.turn) = None;
                            shared.reply(&id, result);
                        });
                    }
                    Err(error) => shared.reply(&id, Err(error)),
                }
            }
            Incoming::Request { id, method, params } => {
                tokio::spawn(async move {
                    let result = shared.handle(&method, &params).await;
                    // The app knows a new conversation only after the answer.
                    let opened = match (&*method, &result) {
                        ("session/new", Ok(answer)) => shared.session(answer).ok(),
                        ("session/resume", Ok(_)) => shared.session(&params).ok(),
                        _ => None,
                    };
                    shared.reply(&id, result);
                    if let Some(session) = opened {
                        shared.greet(&session, method == "session/new");
                    }
                });
            }
            Incoming::Notification { method, params } if method == "session/cancel" => {
                if let Ok(session) = shared.session(&params) {
                    session.stop();
                }
            }
            Incoming::Notification { .. } | Incoming::Noise(_) => {}
        }
    }

    /// Stops all turns, and waits until they have ended their commands.
    pub async fn stop(&self) {
        let sessions: Vec<_> = lock(&self.0.sessions).values().cloned().collect();
        for session in &sessions {
            session.stop();
        }
        for session in &sessions {
            drop(session.talk.lock().await);
        }
    }
}

impl Session {
    fn stop(&self) {
        if let Some(turn) = &*lock(&self.turn) {
            turn.cancel();
        }
    }

    fn mode(&self) -> Mode {
        match lock(&self.choice).mode.as_deref() {
            Some("edit") => Mode::Edit,
            Some("auto") => Mode::Auto,
            Some("full") => Mode::Full,
            Some("plan") => Mode::Plan,
            _ => Mode::Ask,
        }
    }
}

impl Shared {
    fn reply(&self, id: &Value, result: Result<Value, AgentError>) {
        match result {
            Ok(result) => self.peer.answer(id, &result),
            Err(error) => self.peer.refuse(id, error.code, &error.message),
        }
    }

    async fn handle(&self, method: &str, params: &Value) -> Result<Value, AgentError> {
        match method {
            "initialize" => {
                let forms = &params["clientCapabilities"]["elicitation"];
                self.can_question
                    .store(forms.is_object(), Ordering::Relaxed);
                let browser = &params["clientCapabilities"]["_meta"]["lace"]["browser"];
                self.can_browse.store(browser == true, Ordering::Relaxed);
                Ok(self.introduction())
            }
            "authenticate" => self.authenticate(params).await,
            "session/new" => self.create(params),
            "session/resume" => self.resume(params),
            "session/set_config_option" => self.choose(params),
            "_lace/rewind" => self.rewind(params),
            "session/close" => {
                let session = self.session(params)?;
                lock(&self.sessions).remove(&session.id);
                session.stop();
                Ok(json!({}))
            }
            _ => Err(error(METHOD_NOT_FOUND, format!("unknown method {method}"))),
        }
    }

    fn introduction(&self) -> Value {
        json!({
            "protocolVersion": 1,
            "agentInfo": {"name": "lace", "title": "Lace", "version": self.version},
            "agentCapabilities": {
                "loadSession": false,
                "promptCapabilities": {"image": true, "embeddedContext": true},
                "sessionCapabilities": {"resume": {}, "close": {}},
                "_meta": {"lace": {"rewind": true}},
            },
            "authMethods": [{"id": METHOD, "name": "API key"}],
        })
    }

    /// Takes the keys of all services at once. Fails only when none of them can be used.
    async fn authenticate(&self, params: &Value) -> Result<Value, AgentError> {
        let services = params["_meta"]["services"]
            .as_array()
            .filter(|_| params["methodId"] == METHOD)
            .ok_or_else(|| error(INVALID, "services are missing"))?;
        *lock(&self.skills) = Arc::new(Skills::of(&params["_meta"]["skills"]));
        let mut listing = JoinSet::new();
        for (index, given) in services.iter().enumerate() {
            let (name, service, wanted) = service_of(given)
                .ok_or_else(|| error(INVALID, "a service is described wrongly"))?;
            let http = self.http.clone();
            listing.spawn(async move {
                let found = timeout(LISTING, service.models(&http))
                    .await
                    .unwrap_or_else(|_| Err(ApiError::new("The service did not answer.")));
                let (mut models, problem) = match found {
                    Ok(models) => (models, None),
                    Err(problem) => (Vec::new(), Some(problem)),
                };
                // Some servers have no list, so the user can name a model.
                let is_refused = problem.as_ref().is_some_and(|it| it.reason == Reason::Key);
                if let Some(id) = wanted
                    && !is_refused
                    && !models.iter().any(|model| model.id == id)
                {
                    let model = Model {
                        name: id.clone(),
                        id,
                        ..Model::default()
                    };
                    models.insert(0, model);
                }
                let problem = problem.filter(|_| models.is_empty());
                let offer = Offer {
                    name,
                    service,
                    models,
                    problem,
                };
                (index, offer)
            });
        }
        let mut offers = listing.join_all().await;
        offers.sort_by_key(|(index, _)| *index);
        let offers: Vec<Offer> = offers.into_iter().map(|(_, offer)| offer).collect();
        let failure = (!offers.iter().any(|offer| !offer.models.is_empty()))
            .then(|| offers.iter().find_map(Offer::failure))
            .flatten();
        *lock(&self.offers) = Arc::new(offers);
        match failure {
            Some(failure) => Err(failure),
            None => Ok(json!({})),
        }
    }

    fn offers(&self) -> Result<Arc<Vec<Offer>>, AgentError> {
        let offers = lock(&self.offers).clone();
        if offers.iter().any(|offer| !offer.models.is_empty()) {
            return Ok(offers);
        }
        Err(offers
            .iter()
            .find_map(Offer::failure)
            .unwrap_or_else(|| error(AUTH_REQUIRED, "An API key is needed.")))
    }

    fn create(&self, params: &Value) -> Result<Value, AgentError> {
        let offers = self.offers()?;
        let project = self.project(params)?;
        let mut choice = Choice {
            // Rights are given anew for each conversation.
            mode: None,
            ..self.store.last_choice()
        };
        settle(&offers, &mut choice);
        let id = self
            .store
            .create(&choice)
            .map_err(|problem| error(INVALID, format!("cannot store a conversation: {problem}")))?;
        let options = options(&offers, &choice);
        self.insert(&id, project, choice, Vec::new());
        Ok(json!({"sessionId": id, "configOptions": options}))
    }

    fn resume(&self, params: &Value) -> Result<Value, AgentError> {
        let offers = self.offers()?;
        let session = match self.session(params) {
            Ok(session) => session,
            Err(_) => {
                let id = params["sessionId"].as_str().unwrap_or_default();
                let project = self.project(params)?;
                let (choice, history) = self.store.load(id).map_err(|problem| {
                    error(INVALID, format!("cannot read the conversation: {problem}"))
                })?;
                self.insert(id, project, choice, history)
            }
        };
        let mut choice = lock(&session.choice);
        settle(&offers, &mut choice);
        Ok(json!({"configOptions": options(&offers, &choice)}))
    }

    fn project(&self, params: &Value) -> Result<Project, AgentError> {
        let folder = params["cwd"].as_str().unwrap_or_default();
        Project::new(Path::new(folder), &self.home)
            .map_err(|problem| error(INVALID, format!("cannot open {folder}: {problem}")))
    }

    fn insert(
        &self,
        id: &str,
        project: Project,
        choice: Choice,
        history: Vec<Message>,
    ) -> Arc<Session> {
        let session = Arc::new(Session {
            id: id.into(),
            project,
            choice: Mutex::new(choice),
            turn: Mutex::default(),
            talk: AsyncMutex::new(Talk {
                memory: Memory::default(),
                history,
            }),
        });
        lock(&self.sessions).insert(id.into(), session.clone());
        session
    }

    fn session(&self, params: &Value) -> Result<Arc<Session>, AgentError> {
        let id = params["sessionId"].as_str().unwrap_or_default();
        lock(&self.sessions)
            .get(id)
            .cloned()
            .ok_or_else(|| error(INVALID, "there is no such session"))
    }

    fn choose(&self, params: &Value) -> Result<Value, AgentError> {
        let session = self.session(params)?;
        let offers = self.offers()?;
        let value = params["value"].as_str().unwrap_or_default().to_owned();
        let mut choice = lock(&session.choice);
        let options_before = options(&offers, &choice);
        let is_offered = options_before
            .as_array()
            .into_iter()
            .flatten()
            .filter(|option| option["id"] == params["configId"])
            .flat_map(|option| option["options"].as_array().into_iter().flatten())
            .flat_map(|entry| match entry["options"].as_array() {
                Some(group) => group.iter().collect(),
                None => vec![entry],
            })
            .any(|entry| entry["value"] == value.as_str());
        if !is_offered {
            return Err(error(INVALID, "this value is not offered"));
        }
        match params["configId"].as_str() {
            Some("model") => choice.model = Some(value),
            Some("effort") => choice.effort = Some(value).filter(|value| value != DEFAULT),
            _ => choice.mode = Some(value),
        }
        settle(&offers, &mut choice);
        let stored = self.store.choose(&session.id, &choice);
        report(stored.and_then(|()| self.store.keep_choice(&choice)));
        Ok(json!({"configOptions": options(&offers, &choice)}))
    }

    fn begin(
        &self,
        params: &Value,
    ) -> Result<(Arc<Session>, Vec<Part>, CancellationToken), AgentError> {
        let session = self.session(params)?;
        let mut parts = parts(&params["prompt"]);
        if parts.is_empty() {
            return Err(error(INVALID, "the message is empty"));
        }
        if let Some(number) = params["_meta"]["lace"]["turn"].as_u64() {
            parts.insert(0, Part::Turn(number));
        }
        let mut turn = lock(&session.turn);
        if turn.is_some() {
            return Err(error(INVALID, "a turn is in progress"));
        }
        let stopped = CancellationToken::new();
        *turn = Some(stopped.clone());
        drop(turn);
        Ok((session, parts, stopped))
    }

    async fn turn(
        &self,
        session: &Session,
        mut parts: Vec<Part>,
        stopped: &CancellationToken,
    ) -> Result<Value, AgentError> {
        let offers = self.offers()?;
        let choice = {
            let mut choice = lock(&session.choice);
            settle(&offers, &mut choice);
            choice.clone()
        };
        let (offer, model) = choice
            .model
            .as_deref()
            .and_then(|id| find(&offers, id))
            .ok_or_else(|| error(AUTH_REQUIRED, "Choose a model first."))?;
        let has_image = parts.iter().any(|part| matches!(part, Part::Image { .. }));
        if has_image && model.images == Some(false) {
            return Err(error(
                INVALID,
                format!("{} does not take images.", model.name),
            ));
        }
        let front = Stage {
            shared: self,
            session,
        };
        let mut talk = session.talk.lock().await;
        let Talk { memory, history } = &mut *talk;
        memory.skills = lock(&self.skills).clone();
        let written = parts.iter_mut().find_map(|part| match part {
            Part::Text(text) => Some(text),
            _ => None,
        });
        let is_compact = written
            .as_deref()
            .is_some_and(|text| commands::split(text).is_some_and(|(name, _)| name == COMPACT));
        if !is_compact {
            if let Some(text) = written
                && let Some(expanded) = commands::expand(&session.project, &memory.skills, text)
            {
                memory.has_guide |= expanded.contains(GUIDE);
                *text = expanded;
            }
            let message = Message::User(parts);
            front.kept(&message);
            history.push(message);
        }
        let turn = Turn {
            http: &self.http,
            service: &offer.service,
            model,
            effort: choice.effort.as_deref(),
            project: &session.project,
            front: &front,
            stopped,
            memory,
            history,
            limits: Limits::default(),
        };
        let end = if is_compact {
            turn.summarize().await
        } else {
            turn.run().await
        };
        let end = end.map_err(|problem| offer.error(&problem))?;
        Ok(json!({"stopReason": end.reason()}))
    }

    /// Takes back a message and everything after it. Files stay as they are.
    fn rewind(&self, params: &Value) -> Result<Value, AgentError> {
        let session = self.session(params)?;
        let turn = params["turn"]
            .as_u64()
            .ok_or_else(|| error(INVALID, "the turn is missing"))?;
        // Held to the end, so that no turn starts meanwhile.
        let running = lock(&session.turn);
        let Some(mut talk) = running
            .is_none()
            .then(|| session.talk.try_lock().ok())
            .flatten()
        else {
            return Err(error(INVALID, "a turn is in progress"));
        };
        let Talk { memory, history } = &mut *talk;
        let Some(place) = place_of(history, turn) else {
            return Err(error(
                INVALID,
                "This message is part of a summary now, or it is too old.",
            ));
        };
        if place < history.len() {
            self.store
                .rewrite(&session.id, &history[..place])
                .map_err(|problem| {
                    error(INVALID, format!("cannot store the conversation: {problem}"))
                })?;
            history.truncate(place);
            memory.forget();
        }
        Ok(json!({}))
    }

    /// Tells which commands there are, and which services cannot be used while
    /// others can.
    fn greet(&self, session: &Session, is_new: bool) {
        let front = Stage {
            shared: self,
            session,
        };
        if is_new && let Ok(offers) = self.offers() {
            for failure in offers.iter().filter_map(Offer::failure) {
                front.update(json!({
                    "sessionUpdate": "notice",
                    "severity": "warning",
                    "title": failure.message,
                }));
            }
        }
        front.update(json!({
            "sessionUpdate": "available_commands_update",
            "availableCommands": commands::list(&session.project, &lock(&self.skills)),
        }));
    }
}

impl Offer {
    fn failure(&self) -> Option<AgentError> {
        self.problem.as_ref().map(|problem| self.error(problem))
    }

    fn error(&self, problem: &ApiError) -> AgentError {
        let code = match problem.reason {
            Reason::Key => AUTH_REQUIRED,
            _ => INVALID,
        };
        error(code, format!("{}: {}", self.name, problem.message))
    }
}

/// What a turn shows and asks, for one session.
struct Stage<'a> {
    shared: &'a Shared,
    session: &'a Session,
}

impl Front for Stage<'_> {
    fn mode(&self) -> Mode {
        self.session.mode()
    }

    fn switch(&self, mode: Mode) {
        let name = match mode {
            Mode::Ask => "ask",
            Mode::Edit => "edit",
            Mode::Auto => "auto",
            Mode::Full => "full",
            Mode::Plan => "plan",
        };
        let choice = {
            let mut choice = lock(&self.session.choice);
            choice.mode = Some(name.into());
            report(self.shared.store.choose(&self.session.id, &choice));
            choice.clone()
        };
        if let Ok(offers) = self.shared.offers() {
            self.update(json!({
                "sessionUpdate": "config_option_update",
                "configOptions": options(&offers, &choice),
            }));
        }
    }

    fn update(&self, update: Value) {
        self.shared.peer.notify(
            "session/update",
            json!({"sessionId": self.session.id, "update": update}),
        );
    }

    async fn ask(&self, call: Value, options: Value) -> Option<String> {
        let params = json!({
            "sessionId": self.session.id,
            "toolCall": call,
            "options": options,
        });
        let answer = self
            .shared
            .peer
            .call("session/request_permission", params)
            .await
            .ok()?;
        let outcome = &answer["outcome"];
        (outcome["outcome"] == "selected")
            .then(|| outcome["optionId"].as_str().map(str::to_owned))
            .flatten()
    }

    fn can_question(&self) -> bool {
        self.shared.can_question.load(Ordering::Relaxed)
    }

    async fn question(&self, message: String, schema: Value) -> Option<Value> {
        let params = json!({
            "sessionId": self.session.id,
            "mode": "form",
            "message": message,
            "requestedSchema": schema,
        });
        let peer = &self.shared.peer;
        peer.call("elicitation/create", params).await.ok()
    }

    fn can_browse(&self) -> bool {
        self.shared.can_browse.load(Ordering::Relaxed)
    }

    async fn browse(&self, mut step: Value) -> Option<Value> {
        step["sessionId"] = self.session.id.as_str().into();
        self.shared.peer.call("_lace/browser", step).await.ok()
    }

    async fn terminal(&self, mut step: Value) -> Option<Value> {
        step["sessionId"] = self.session.id.as_str().into();
        self.shared.peer.call("_lace/terminal", step).await.ok()
    }

    fn kept(&self, message: &Message) {
        report(self.shared.store.append(&self.session.id, message));
    }

    fn rewritten(&self, history: &[Message]) {
        report(self.shared.store.rewrite(&self.session.id, history));
    }
}

/// Where the message of a turn is in the history. The end when it never got
/// there, and nothing when it is gone or has no number.
fn place_of(history: &[Message], turn: u64) -> Option<usize> {
    let mut numbered = history
        .iter()
        .enumerate()
        .filter_map(|(index, message)| match message {
            Message::User(parts) => parts.iter().find_map(|part| match part {
                Part::Turn(number) => Some((index, *number)),
                _ => None,
            }),
            _ => None,
        })
        .peekable();
    match numbered.peek() {
        None => history.is_empty().then_some(0),
        // Later messages than this one are here, but earlier ones have no
        // number: it may be one of those.
        Some((index, first)) if *first > turn => (*index == 0).then_some(0),
        Some(_) => numbered
            .find(|(_, number)| *number >= turn)
            .map_or(Some(history.len()), |(index, _)| Some(index)),
    }
}

/// A conversation that cannot be stored still goes on.
fn report(result: std::io::Result<()>) {
    if let Err(problem) = result {
        eprintln!("cannot store the conversation: {problem}");
    }
}

fn service_of(given: &Value) -> Option<(String, Service, Option<String>)> {
    let text = |name: &str| {
        let text = given[name].as_str()?.trim();
        (!text.is_empty()).then(|| text.to_owned())
    };
    let id = text("id").filter(|id| !id.contains('/'))?;
    let service = Service {
        wire: serde_json::from_value(given["wire"].clone()).ok()?,
        url: text("url")?.trim_end_matches('/').into(),
        // A server on the phone itself may need none.
        key: text("key").unwrap_or_default(),
        id: id.clone(),
    };
    Some((text("name").unwrap_or(id), service, text("model")))
}

fn find<'a>(offers: &'a [Offer], id: &str) -> Option<(&'a Offer, &'a Model)> {
    let (service, model) = id.split_once('/')?;
    let offer = offers.iter().find(|offer| offer.service.id == service)?;
    let model = offer.models.iter().find(|it| it.id == model)?;
    Some((offer, model))
}

/// Makes a choice possible with the services there are now.
fn settle(offers: &[Offer], choice: &mut Choice) {
    if choice
        .model
        .as_deref()
        .is_none_or(|id| find(offers, id).is_none())
    {
        choice.model = offers.iter().find_map(|offer| {
            let model = offer.models.first()?;
            Some(format!("{}/{}", offer.service.id, model.id))
        });
    }
    let model = choice.model.as_deref().and_then(|id| find(offers, id));
    choice.effort = choice
        .effort
        .take()
        .filter(|effort| model.is_some_and(|(_, model)| model.efforts.contains(effort)));
}

const DEFAULT: &str = "default";

fn options(offers: &[Offer], choice: &Choice) -> Value {
    let groups: Vec<Value> = offers
        .iter()
        .filter(|offer| !offer.models.is_empty())
        .map(|offer| {
            let models: Vec<Value> = offer
                .models
                .iter()
                .map(|model| {
                    json!({
                        "value": format!("{}/{}", offer.service.id, model.id),
                        "name": model.name,
                    })
                })
                .collect();
            json!({"group": offer.service.id, "name": offer.name, "options": models})
        })
        .collect();
    let mut options = vec![json!({
        "id": "model",
        "name": "Model",
        "category": "model",
        "type": "select",
        "currentValue": choice.model,
        "options": groups,
    })];
    let model = choice.model.as_deref().and_then(|id| find(offers, id));
    if let Some((_, model)) = model
        && !model.efforts.is_empty()
    {
        let mut efforts = vec![json!({"value": DEFAULT, "name": "Default"})];
        efforts.extend(model.efforts.iter().map(|effort| {
            let mut name = effort.clone();
            name[..1].make_ascii_uppercase();
            json!({"value": effort, "name": name})
        }));
        options.push(json!({
            "id": "effort",
            "name": "Effort",
            "category": "thought_level",
            "type": "select",
            "currentValue": choice.effort.as_deref().unwrap_or(DEFAULT),
            "options": efforts,
        }));
    }
    options.push(json!({
        "id": "mode",
        "name": "Mode",
        "category": "mode",
        "type": "select",
        "currentValue": choice.mode.as_deref().unwrap_or("ask"),
        "options": [
            {
                "value": "ask",
                "name": "Ask",
                "description": "Asks before every change and command",
            },
            {
                "value": "edit",
                "name": "Edit",
                "description": "Edits files in the project without asking. Commands still ask",
            },
            {
                "value": "auto",
                "name": "Auto",
                "description": "Also runs commands and opens web pages without asking. Asks \
                                before risky commands, secrets, and changes outside the project",
            },
            {
                "value": "full",
                "name": "Full access",
                "description": "Never asks. The agent can change and delete everything that you \
                                can",
            },
            {
                "value": "plan",
                "name": "Plan",
                "description": "Reads only, and proposes a plan",
            },
        ],
    }));
    Value::Array(options)
}

/// The content blocks of a message, in the form that every service takes.
fn parts(prompt: &Value) -> Vec<Part> {
    let blocks = prompt.as_array().into_iter().flatten();
    blocks
        .filter_map(|block| {
            let text = |value: &Value| value.as_str().map(str::to_owned);
            match block["type"].as_str()? {
                "text" => text(&block["text"])
                    .filter(|text| !text.trim().is_empty())
                    .map(Part::Text),
                "image" => Some(Part::Image {
                    mime: text(&block["mimeType"])?,
                    data: text(&block["data"])?,
                }),
                "resource_link" => Some(Part::Text(format!(
                    "Attached file: {}",
                    readable(block["uri"].as_str()?)
                ))),
                "resource" => {
                    let resource = &block["resource"];
                    let content = resource["text"].as_str()?;
                    let fence = fence(content);
                    Some(Part::Text(format!(
                        "From {}:\n{fence}\n{content}\n{fence}",
                        readable(resource["uri"].as_str().unwrap_or("the user"))
                    )))
                }
                _ => None,
            }
        })
        .collect()
}

/// A fence that the content cannot close.
fn fence(content: &str) -> String {
    let longest = content
        .split(|character| character != '`')
        .map(str::len)
        .max()
        .unwrap_or(0);
    "`".repeat(longest.max(2) + 1)
}

/// The path of a `file:` address, and other addresses as they are.
fn readable(uri: &str) -> String {
    let Some(path) = uri.strip_prefix("file://") else {
        return uri.into();
    };
    let mut bytes = Vec::with_capacity(path.len());
    let mut rest = path.as_bytes();
    while let Some((first, after)) = rest.split_first() {
        let code = (*first == b'%')
            .then(|| after.get(..2))
            .flatten()
            .and_then(|digits| std::str::from_utf8(digits).ok())
            .and_then(|digits| u8::from_str_radix(digits, 16).ok());
        bytes.push(code.unwrap_or(*first));
        rest = if code.is_some() { &after[2..] } else { after };
    }
    String::from_utf8_lossy(&bytes).into_owned()
}

#[cfg(test)]
mod tests;
