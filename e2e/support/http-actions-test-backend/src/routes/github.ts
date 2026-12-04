import {
  type Context,
  type Reply,
  type Route,
  bearerToken,
  isRecord,
  json,
} from "../http.ts";

const API_VERSION = "2022-11-28";
const ACCEPT = "application/vnd.github+json";

function createIssue(ctx: Context): Reply {
  if (bearerToken(ctx.req) !== ctx.config.githubToken) {
    return json(401, { message: "Bad credentials" });
  }
  if (!(ctx.req.headers.accept ?? "").includes(ACCEPT)) {
    return json(415, { message: `The Accept header must include ${ACCEPT}.` });
  }
  if (ctx.req.headers["x-github-api-version"] !== API_VERSION) {
    return json(400, {
      message: `X-GitHub-Api-Version must be ${API_VERSION}.`,
    });
  }

  const body = ctx.body.kind === "json" ? ctx.body.value : undefined;
  const title = isRecord(body) ? body.title : undefined;
  if (typeof title !== "string" || title.trim() === "") {
    return json(422, {
      message: "Validation Failed",
      errors: [{ resource: "Issue", code: "missing_field", field: "title" }],
    });
  }

  const { owner = "", repo = "" } = ctx.params;
  const repoKey = `${owner}/${repo}`;
  const number = (ctx.state.issueCountByRepo.get(repoKey) ?? 0) + 1;
  ctx.state.issueCountByRepo.set(repoKey, number);
  return json(201, {
    number,
    title,
    body: isRecord(body) ? (body.body ?? null) : null,
    state: "open",
    html_url: `https://github.example/${repoKey}/issues/${number}`,
  });
}

export const githubRoutes: Route[] = [
  {
    method: "POST",
    path: /^\/github\/repos\/(?<owner>[^/]+)\/(?<repo>[^/]+)\/issues$/,
    handle: createIssue,
  },
];
