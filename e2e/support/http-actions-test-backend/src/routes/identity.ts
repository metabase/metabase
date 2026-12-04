import {
  ANY_METHOD,
  type Context,
  type Reply,
  type Route,
  errorReply,
  json,
} from "../http.ts";
import { identityUser } from "../identity.ts";

function whoami(ctx: Context): Reply {
  switch (ctx.identity.status) {
    case "absent":
      return errorReply(401, "The X-Metabase-Identity header is missing.");
    case "invalid":
      return errorReply(
        401,
        `Invalid X-Metabase-Identity: ${ctx.identity.reason}`,
      );
    case "valid":
      return json(200, {
        user: identityUser(ctx.identity.claims, ctx.config),
        claims: ctx.identity.claims,
      });
  }
}

export const identityRoutes: Route[] = [
  { method: ANY_METHOD, path: /^\/identity\/whoami$/, handle: whoami },
];
