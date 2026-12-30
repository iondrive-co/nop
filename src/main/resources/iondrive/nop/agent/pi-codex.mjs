import { builtinProviders } from "@earendil-works/pi-ai/providers/all"
import { spawn } from "node:child_process"
import { readFileSync } from "node:fs"
import { join } from "node:path"
import { createInterface } from "node:readline"

const home = process.env.HOME
const codexHome = join(home, ".codex")
const source = "Codex account in nop"

// Pi itself derives the ChatGPT workspace from the access token. Check both the
// workspace and the user, since two members can share the same workspace.
function current() {
    try {
        const { tokens } = JSON.parse(readFileSync(join(codexHome, "auth.json"), "utf8"))
        const token = tokens.access_token
        const claims = JSON.parse(Buffer.from(token.split(".")[1], "base64url").toString())
        const auth = claims["https://api.openai.com/auth"]
        const account = auth.chatgpt_account_id
        const user = auth.chatgpt_user_id || claims.sub
        if (account && account === tokens.account_id && user && Number.isFinite(claims.exp)) {
            return { account, user, token, expires: claims.exp * 1000 }
        }
    } catch { /* Never include credential file contents in a diagnostic. */ }
    throw new Error("Sign in to Codex with ChatGPT in nop Agent settings and reopen this session.")
}

// Only Codex may rotate its refresh token. Let its app-server update the same
// file used by native sessions, without putting any credentials on the command line.
async function refresh() {
    const child = spawn("@@CODEX@@", ["app-server"], {
        cwd: home, env: { ...process.env, CODEX_HOME: codexHome },
        stdio: ["pipe", "pipe", "ignore"], timeout: 30000
    })
    const lines = createInterface({ input: child.stdout })
    const send = message => child.stdin.write(JSON.stringify(message) + "\n")
    child.on("error", () => lines.close())
    child.stdin.on("error", () => lines.close())
    try {
        send({ id: 1, method: "initialize", params: { clientInfo: { name: "nop", version: "1.0" } } })
        for await (const line of lines) {
            const { id, result, error } = JSON.parse(line)
            if (error) break
            if (id === 1 && result) {
                send({ method: "initialized" })
                send({ id: 2, method: "account/read", params: { refreshToken: true } })
            } else if (id === 2 && result) return
        }
    } finally {
        lines.close()
        child.kill()
    }
    throw new Error("Codex could not refresh its sign-in. Sign in again in nop Agent settings.")
}

export default function (pi) {
    const provider = builtinProviders().find(p => p.id === "openai-codex")
    let selected
    try {
        const { account, user } = current()
        selected = { account, user }
    } catch { /* Still replace Pi's login handler when signed out. */ }
    function readSelected() {
        const login = current()
        if (login.account !== selected?.account || login.user !== selected?.user) {
            throw new Error("The Codex account changed. Reopen this session in nop.")
        }
        return login
    }
    // An ambient provider has no /login handler. Keep Pi's Codex models and
    // transport, but never let a Pi login replace the selected native account.
    pi.registerProvider({ ...provider, auth: { apiKey: {
        name: source,
        async check() { return selected && { type: "api_key", source } },
        async resolve() {
            let login = readSelected()
            if (login.expires <= Date.now() + 60000) {
                await refresh()
                login = readSelected()
                if (login.expires <= Date.now()) throw new Error("Codex sign-in expired.")
            }
            return { auth: { apiKey: login.token }, source }
        }
    } } })
}
