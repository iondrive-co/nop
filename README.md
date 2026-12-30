# nop

Cross platform editor and change reviewer with built in multi-agent account management.

Download the latest installer for your platform from the
[releases page](https://github.com/iondrive-co/nop/releases/latest):

<!-- screenshot -->

### Run coding agents beside your code

Claude Code, Codex and Antigravity sessions from any of your accounts can run in tabs next to the editor. 
Agents can message each other (by default with you approving each but this can be made automatic per project)
and can share memory.

Select **Use Pi** on a Codex or local model card to start or hand over a session using
[Pi](https://pi.dev/) 1.7 or newer. Each new choice starts unchecked. Reopening a Pi conversation keeps it in Pi.
For Codex, start a regular Pi session and run `/login openai-codex` once for that account before handing work to it.
Local models use the configured server’s OpenAI-compatible `/v1/models` and `/v1/chat/completions` endpoints.

Open **Agent → Settings → Pi system prompt** to add instructions for Pi across all projects or replace its built-in prompt.
Choose **Restore default** and **Save** to let Pi choose its prompt again. Changes take effect the next time Pi starts, including on resume or handover.

![A Claude Code session, with every account's usage along the bottom](docs/screenshots/latest-agents.png)

### Review what changed

![A side-by-side diff](docs/screenshots/latest-diff.png)

### Manage all your accounts in one place

Set each account's model and thinking level and resume it or hand it over to another provider when it hits a quota.

![The agent accounts settings](docs/screenshots/latest-accounts.png)

### Track where your usage goes

See what percentage of your quota goes to different models and tasks.

![Agent usage breakdown by model and task](docs/screenshots/latest-usage.png)

### Keep projects in tabs

Open several projects in one window, each with its own file tree and editor tabs.

![Several projects open as tabs](docs/screenshots/latest-preview.png)

<!-- screenshot -->

## Shortcuts

- Ctrl click on an element to jump to source
- Ctrl F search within current file
- Ctrl R to find and replace within current file
- Ctrl Shift F to search across all files
- Shift-Shift to search for a file or Java class, including dependencies and JDK classes
- F4 from a diff to open the file
- F5 reload git status / re-read active tab from disk
- `Alt F7` list references to the open Java class, or to the selected name
- `Shift F6` rename
- `Ctrl+Alt+Left` previous file

When a file or directory is selected:
    - `Delete` — remove it from disk
    - `Ctrl C` — copy to clipboard
    - `Ctrl V` — paste the clipboard into the selected directory, or beside the selected file.
    - `F2` — rename
    - `H` — open a git history tab
    - `B` — toggle the git blame column in the editor

In a terminal, a launcher run or an agent session:
    - `Shift Enter` — insert a newline
    - `Ctrl C` — copy selection or interupt run if nothing selected
    - `Ctrl Shift V` or `Shift Insert` — paste (text, copied files, or clipboard images as paths)
    - `Ctrl Shift S` — select an area of the screen to show the agent directly

## Troubleshooting

Check `$XDG_CONFIG_HOME/nop/nop.log` (default `~/.config/nop/nop.log`), and file an issue if necessary.
