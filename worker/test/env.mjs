import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
export const workerRoot = path.resolve(here, "..");
export const repoRoot = path.resolve(workerRoot, "..");

/** Parses worker/.dev.vars (dotenv subset used by wrangler) and loads the Firebase API key for Auth REST. */
export function loadTestEnv() {
  const text = fs.readFileSync(path.join(workerRoot, ".dev.vars"), "utf8");
  const vars = {};
  for (const line of text.split(/\r?\n/)) {
    if (!line || line.startsWith("#")) continue;
    const i = line.indexOf("=");
    if (i <= 0) continue;
    let value = line.slice(i + 1);
    if (value.startsWith('"') && value.endsWith('"')) value = JSON.parse(value);
    vars[line.slice(0, i)] = value;
  }
  const googleServices = JSON.parse(fs.readFileSync(path.join(repoRoot, "app", "google-services.json"), "utf8"));
  const apiKey = googleServices.client[0].api_key[0].current_key;
  const env = {
    FIREBASE_PROJECT_ID: vars.FIREBASE_PROJECT_ID,
    FIREBASE_SERVICE_ACCOUNT_BASE64: vars.FIREBASE_SERVICE_ACCOUNT_BASE64,
  };
  if (!env.FIREBASE_PROJECT_ID || !env.FIREBASE_SERVICE_ACCOUNT_BASE64 || !apiKey) {
    throw new Error("Missing local test configuration (.dev.vars or app/google-services.json)");
  }
  return { env, apiKey, projectId: env.FIREBASE_PROJECT_ID };
}

export async function signUpTestUser(apiKey, label) {
  const email = `${label}.worker.${Date.now()}.${Math.floor(Math.random() * 1e6)}@example.test`;
  const res = await fetch(`https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=${apiKey}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ email, password: "WorkerTest123!", returnSecureToken: true }),
  });
  const json = await res.json();
  if (!res.ok || !json.idToken) throw new Error(`Auth signUp failed: ${JSON.stringify(json).slice(0, 400)}`);
  return { email, token: json.idToken, uid: json.localId };
}

export async function deleteTestUser(apiKey, idToken) {
  await fetch(`https://identitytoolkit.googleapis.com/v1/accounts:delete?key=${apiKey}`, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ idToken }),
  }).catch(() => undefined);
}
