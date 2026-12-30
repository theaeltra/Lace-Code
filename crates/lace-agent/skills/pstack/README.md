# pstack

Skills by Lauren Tan, under the MIT license in `LICENSE`.

- Source: https://github.com/cursor/plugins/tree/main/pstack
- Commit: `af458a9b16b38f5777f6961c27cd628910380dfa`

The files are unchanged. They are written for Cursor, so `src/skills.rs` tells
the model how to follow them in Lace.

Left out, because they need something that Lace does not have: `make-bot-ui`,
`ketchup-video`, `poteto-help`, `recall`, `setup-pstack`, `statechart`, `swarm`,
the agent `poteto-agent`, and the programs in `poteto-mode/scripts` that need
Bun.

To update, copy the same folders again, change the commit above, and run
`cargo test -p lace-agent skills`.
