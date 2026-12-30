import { spawnSync } from "node:child_process"
import { fileURLToPath } from "node:url"

// Pass input on stdin so a tool's arguments never appear in another process's argv.
function hook(script, arg, payload) {
    const path = fileURLToPath(new URL(script, import.meta.url))
    const result = spawnSync("@@PYTHON@@", ["-I", "-S", path, arg], {
        input: JSON.stringify(payload), encoding: "utf8", timeout: 10000
    })
    if (result.status === 0 && result.stdout) {
        try { return JSON.parse(result.stdout) } catch { return }
    }
}

export default function (pi) {
    pi.on("tool_call", (event, ctx) => {
        const answer = hook("nop-address-guard", "pi", {
            tool_name: event.toolName, tool_input: event.input, cwd: ctx.cwd
        })?.hookSpecificOutput
        if (answer?.permissionDecision === "deny") {
            return { block: true, reason: answer.permissionDecisionReason }
        }
    })
    pi.on("agent_start", () => { hook("nop-activity", "working", {}) })
    pi.on("agent_end", () => { hook("nop-activity", "idle", {}) })
}
