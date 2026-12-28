/// What a piece of code is. The app gives each style a color from the theme.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
#[repr(u8)]
pub enum Style {
    Plain,
    Comment,
    String,
    Escape,
    Number,
    Keyword,
    Control,
    Function,
    Type,
    Variable,
    Property,
    Constant,
    Tag,
    Attribute,
    Operator,
    Punctuation,
    Label,
    Heading,
    Strong,
    Emphasis,
    Link,
    Code,
    Invalid,
    /// A control character that is drawn as a mark.
    Hidden,
}

impl Style {
    pub const ALL: [Self; 24] = [
        Self::Plain,
        Self::Comment,
        Self::String,
        Self::Escape,
        Self::Number,
        Self::Keyword,
        Self::Control,
        Self::Function,
        Self::Type,
        Self::Variable,
        Self::Property,
        Self::Constant,
        Self::Tag,
        Self::Attribute,
        Self::Operator,
        Self::Punctuation,
        Self::Label,
        Self::Heading,
        Self::Strong,
        Self::Emphasis,
        Self::Link,
        Self::Code,
        Self::Invalid,
        Self::Hidden,
    ];

    /// The TextMate scope that VS Code themes use for this style.
    pub fn scope(self) -> &'static str {
        match self {
            Self::Plain => "source",
            Self::Comment => "comment",
            Self::String => "string",
            Self::Escape => "constant.character.escape",
            Self::Number => "constant.numeric",
            Self::Keyword => "keyword",
            Self::Control => "keyword.control",
            Self::Function => "entity.name.function",
            Self::Type => "entity.name.type",
            Self::Variable => "variable",
            Self::Property => "variable.other.property",
            Self::Constant => "variable.other.constant",
            Self::Tag => "entity.name.tag",
            Self::Attribute => "entity.other.attribute-name",
            Self::Operator => "keyword.operator",
            Self::Punctuation => "punctuation",
            Self::Label => "entity.name.label",
            Self::Heading => "markup.heading",
            Self::Strong => "markup.bold",
            Self::Emphasis => "markup.italic",
            Self::Link => "markup.underline.link",
            Self::Code => "markup.inline.raw",
            Self::Invalid => "invalid",
            Self::Hidden => "editorUnicodeHighlight",
        }
    }

    pub(super) fn from_capture(name: &str) -> Option<Self> {
        let mut name = name;
        loop {
            let style = match name {
                "none" | "embedded" => Self::Plain,
                "comment" => Self::Comment,
                "string" | "string.special" => Self::String,
                "escape" | "string.escape" => Self::Escape,
                "number" => Self::Number,
                "keyword"
                | "constant.builtin"
                | "variable.builtin"
                | "boolean"
                | "type.builtin.keyword"
                | "charset"
                | "import"
                | "keyframes"
                | "media"
                | "supports" => Self::Keyword,
                "keyword.control" => Self::Control,
                "function" => Self::Function,
                "type" | "constructor" | "namespace" => Self::Type,
                "variable" => Self::Variable,
                "property" | "string.special.key" => Self::Property,
                "constant" => Self::Constant,
                "tag" => Self::Tag,
                "attribute" => Self::Attribute,
                "operator" => Self::Operator,
                "punctuation" => Self::Punctuation,
                "label" => Self::Label,
                "text.title" => Self::Heading,
                "text.strong" => Self::Strong,
                "text.emphasis" => Self::Emphasis,
                "text.uri" => Self::Link,
                "text.reference" => Self::Property,
                "text.literal" => Self::Code,
                "tag.error" => Self::Invalid,
                _ => {
                    name = name.rsplit_once('.')?.0;
                    continue;
                }
            };
            return Some(style);
        }
    }

    /// VS Code colors words that steer the program differently from words that
    /// declare something. The grammars call both a keyword.
    pub(super) fn for_keyword(word: &str) -> Self {
        match word {
            "if" | "else" | "elif" | "for" | "while" | "loop" | "match" | "switch" | "case"
            | "default" | "do" | "break" | "continue" | "return" | "yield" | "await" | "try"
            | "catch" | "finally" | "throw" | "raise" | "except" | "with" | "import" | "from"
            | "export" | "as" | "use" | "when" | "then" | "fi" | "done" | "esac" | "until"
            | "select" | "pass" | "return@" | "assert" => Self::Control,
            _ => Self::Keyword,
        }
    }
}
