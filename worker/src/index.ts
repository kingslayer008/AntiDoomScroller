import { handleRequest, type WaitUntilContext } from "./app";
import type { Env } from "./firebase";

export default {
  async fetch(request: Request, env: Env, ctx: WaitUntilContext): Promise<Response> {
    return handleRequest(request, env, ctx);
  },
};
