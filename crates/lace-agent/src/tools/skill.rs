use super::{Action, Done, Front, Trouble, failed};

impl<F: Front> Action<'_, F> {
    pub(super) fn read_skill(&mut self) -> Result<Done, Trouble> {
        let name = self.text("name").unwrap_or_default().trim().to_owned();
        let file = self.input["file"].as_str().unwrap_or_default().trim();
        let found = self.memory.skills.read(&name, file, self.memory.has_guide);
        let title = if file.is_empty() {
            format!("Skill {name}")
        } else {
            format!("Skill {name}, {file}")
        };
        self.show(&title, "read", None, None);
        match found {
            Ok(output) => {
                self.memory.has_guide = true;
                Ok(Done {
                    output,
                    shown: None,
                    image: None,
                })
            }
            Err(message) => failed(message),
        }
    }
}
