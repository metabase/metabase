#!/usr/bin/env node
/**
 * Subpath smoke check. Crawls Metabase through the prefix-stripping proxy in ./Caddyfile and fails
 * when a request, a main-frame navigation or a link leaves the subpath or carries the prefix twice,
 * when a page throws an error, or when the instance lacks content for one of the routes.
 *
 * Env:
 *   SUBPATH_ORIGIN     proxy origin, default http://localhost:4100
 *   SUBPATH_PREFIX     default /metabase
 *   SUBPATH_PROXY_LOG  the proxy's JSON access log, checked for X-Subpath-Leak responses
 *   CHROME_PATH        Chrome or Chromium executable
 *   PLAYWRIGHT_CORE    path to the playwright-core package, default "playwright-core"
 */
import fs from "fs";
import { createRequire } from "module";

// The members of playwright-core that the crawl uses. The workflow installs the package outside the
// repo, so its own types are out of reach here.
interface Request {
  url(): string;
  resourceType(): string;
}

interface Frame {
  url(): string;
}

interface Locator {
  fill(value: string): Promise<void>;
  click(): Promise<void>;
}

interface Page {
  on(event: "framenavigated", listener: (frame: Frame) => void): void;
  on(event: "pageerror", listener: (error: Error) => void): void;
  mainFrame(): Frame;
  goto(
    url: string,
    options?: { waitUntil?: "load"; timeout?: number },
  ): Promise<unknown>;
  waitForLoadState(
    state: "networkidle",
    options?: { timeout?: number },
  ): Promise<void>;
  waitForURL(
    predicate: (url: URL) => boolean,
    options?: { timeout?: number },
  ): Promise<void>;
  $$eval<Result>(
    selector: string,
    pageFunction: (elements: Element[]) => Result,
  ): Promise<Result>;
  getByLabel(text: RegExp): Locator;
  getByRole(role: "button", options?: { name?: RegExp }): Locator;
}

interface BrowserContext {
  on(event: "request", listener: (request: Request) => void): void;
  newPage(): Promise<Page>;
}

interface Browser {
  newContext(options?: {
    viewport?: { width: number; height: number };
  }): Promise<BrowserContext>;
  close(): Promise<void>;
}

interface PlaywrightCore {
  chromium: {
    launch(options?: {
      executablePath?: string;
      args?: string[];
    }): Promise<Browser>;
  };
}

type Ids = Record<
  "database" | "table" | "card" | "model" | "dashboard" | "collection",
  number
>;

type RouteRef = { current: string };

type Leak = { route: string; kind: string; problem: Problem; url: string };

type Findings = {
  routes: string[];
  leaks: Leak[];
  pageErrors: { route: string; message: string }[];
};

/** A line of the proxy's JSON access log. */
type ProxyLogEntry = {
  request: { method: string; uri: string };
  resp_headers?: Record<string, string[]>;
};

const { chromium }: PlaywrightCore = createRequire(import.meta.url)(
  process.env.PLAYWRIGHT_CORE || "playwright-core",
);

const ORIGIN = process.env.SUBPATH_ORIGIN || "http://localhost:4100";
const PREFIX = (process.env.SUBPATH_PREFIX || "/metabase").replace(/\/$/, "");
const BASE = ORIGIN + PREFIX;
const EMAIL = "subpath-smoke@example.com";
const PASSWORD = "Subpath-smoke-1!";

const AUTHENTICATED_ROUTES = (ids: Ids) => [
  "/",
  "/collection/root",
  `/collection/${ids.collection}`,
  "/browse/databases",
  `/browse/databases/${ids.database}`,
  "/browse/models",
  "/browse/metrics",
  `/question/${ids.card}`,
  `/question/${ids.card}/notebook`,
  `/model/${ids.model}`,
  `/dashboard/${ids.dashboard}`,
  `/table/${ids.table}`,
  `/reference/databases/${ids.database}`,
  "/question/notebook",
  "/model/new",
  "/search?q=orders",
  "/trash",
  "/account/profile",
  "/account/notifications",
  "/admin/settings/general",
  "/admin/settings/email",
  "/admin/settings/authentication",
  "/admin/people",
  "/admin/databases",
  "/admin/datamodel",
  "/admin/permissions/data",
  "/admin/performance",
  "/admin/embedding",
  "/admin/tools/help",
  "/data-studio",
  "/document/new",
];

const ANONYMOUS_ROUTES = [
  "/auth/login",
  "/auth/forgot_password",
  "/question/1",
];

const OUTSIDE = "left the subpath";
const PREFIX_TWICE = "prefix twice";

type Problem = typeof OUTSIDE | typeof PREFIX_TWICE;

const isUnder = (pathname: string, prefix: string) =>
  pathname === prefix || pathname.startsWith(prefix + "/");

/** What is wrong with a URL: OUTSIDE, PREFIX_TWICE, or null when it is fine. */
function subpathProblem(url: string): Problem | null {
  let parsed;
  try {
    parsed = new URL(url, BASE + "/");
  } catch {
    return null;
  }
  if (parsed.origin !== ORIGIN) {
    // Links to other sites are not root-relative URLs.
    return null;
  }
  if (!isUnder(parsed.pathname, PREFIX)) {
    return OUTSIDE;
  }
  return isUnder(parsed.pathname, PREFIX + PREFIX) ? PREFIX_TWICE : null;
}

async function api<Result>(
  method: string,
  path: string,
  { body, session }: { body?: unknown; session?: string } = {},
): Promise<Result> {
  const response = await fetch(BASE + path, {
    method,
    headers: {
      "content-type": "application/json",
      ...(session ? { "x-metabase-session": session } : {}),
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  const text = await response.text();
  if (!response.ok) {
    throw new Error(`${method} ${path} -> ${response.status}: ${text}`);
  }
  // The caller names the shape of the response.
  return (text ? JSON.parse(text) : null) as Result;
}

async function setUpInstance(): Promise<string> {
  const properties = await api<Record<string, unknown>>(
    "GET",
    "/api/session/properties",
  );
  if (!properties["has-user-setup"]) {
    await api("POST", "/api/setup", {
      body: {
        token: properties["setup-token"],
        user: {
          email: EMAIL,
          password: PASSWORD,
          first_name: "Subpath",
          last_name: "Smoke",
          site_name: "Subpath smoke",
        },
        prefs: { site_name: "Subpath smoke", site_locale: "en" },
      },
    });
  }
  const { id: session } = await api<{ id: string }>("POST", "/api/session", {
    body: { username: EMAIL, password: PASSWORD },
  });
  return session;
}

async function findIds(session: string): Promise<Ids> {
  const get = <Result>(path: string) => api<Result>("GET", path, { session });
  const [cards, dashboards, collections, databases] = await Promise.all([
    get<{ id: number; type: string }[]>("/api/card?f=all"),
    get<{ id: number }[]>("/api/dashboard/"),
    get<{ id: number | string }[]>("/api/collection"),
    get<{ data: { id: number }[] }>("/api/database"),
  ]);
  const database = databases.data[0];
  const metadata =
    database &&
    (await get<{ tables: { id: number }[] }>(
      `/api/database/${database.id}/metadata`,
    ));
  const ids: Partial<Ids> = {
    database: database?.id,
    table: metadata?.tables[0]?.id,
    card: cards.find((card) => card.type === "question")?.id,
    model: cards.find((card) => card.type === "model")?.id,
    dashboard: dashboards[0]?.id,
    collection: collections.find(
      (c): c is { id: number } => typeof c.id === "number",
    )?.id,
  };
  // Object.keys types the keys as string.
  const missing = (Object.keys(ids) as (keyof Ids)[]).filter(
    (key) => ids[key] == null,
  );
  if (missing.length > 0) {
    throw new Error(
      `The instance has no ${missing.join(", ")}: the crawl needs one of each.`,
    );
  }
  // Nothing is missing, so every id is set.
  return ids as Ids;
}

/** Records every request, main-frame navigation and page error of a browser context. */
function watch(
  context: BrowserContext,
  page: Page,
  findings: Findings,
  routeRef: RouteRef,
) {
  context.on("request", (request) => {
    const problem = subpathProblem(request.url());
    if (problem) {
      findings.leaks.push({
        route: routeRef.current,
        kind: `request:${request.resourceType()}`,
        problem,
        url: request.url(),
      });
    }
  });
  page.on("framenavigated", (frame) => {
    const problem = frame === page.mainFrame() && subpathProblem(frame.url());
    if (problem) {
      findings.leaks.push({
        route: routeRef.current,
        kind: "navigation",
        problem,
        url: frame.url(),
      });
    }
  });
  page.on("pageerror", (error) => {
    findings.pageErrors.push({
      route: routeRef.current,
      message: String(error.message).slice(0, 300),
    });
  });
}

async function visit(
  page: Page,
  route: string,
  findings: Findings,
  routeRef: RouteRef,
) {
  routeRef.current = route;
  findings.routes.push(route);
  await page.goto(BASE + route, { waitUntil: "load", timeout: 60000 });
  await page
    .waitForLoadState("networkidle", { timeout: 15000 })
    .catch(() => {});
  const hrefs = await page.$$eval("a[href]", (anchors) =>
    anchors.map((anchor) => anchor.getAttribute("href")),
  );
  for (const href of hrefs) {
    if (!href || /^(#|mailto:|tel:|javascript:)/.test(href)) {
      continue;
    }
    const problem = subpathProblem(href);
    if (problem) {
      findings.leaks.push({ route, kind: "link", problem, url: href });
    }
  }
}

function readProxyLeaks(): Leak[] {
  const log = process.env.SUBPATH_PROXY_LOG;
  if (!log || !fs.existsSync(log)) {
    return [];
  }
  return fs
    .readFileSync(log, "utf8")
    .split("\n")
    .filter(Boolean)
    .map((line): ProxyLogEntry => JSON.parse(line))
    .map((entry) => ({
      route: "(proxy log)",
      kind: `proxy:${entry.request.method}`,
      problem: entry.resp_headers?.["X-Subpath-Leak"]
        ? OUTSIDE
        : subpathProblem(entry.request.uri) === PREFIX_TWICE
          ? PREFIX_TWICE
          : null,
      url: entry.request.uri,
    }))
    .filter((leak): leak is Leak => leak.problem !== null);
}

/**
 * One leak per URL that was requested and one per URL that was linked. The browser and the proxy
 * log both record a request, the browser with the origin and the log without.
 */
function dedupe(leaks: Leak[]): Leak[] {
  const seen = new Set<string>();
  return leaks.filter((leak) => {
    const { pathname, search } = new URL(leak.url, BASE + "/");
    const key = `${leak.kind === "link"} ${pathname}${search}`;
    if (seen.has(key)) {
      return false;
    }
    seen.add(key);
    return true;
  });
}

async function main() {
  const session = await setUpInstance();
  const ids = await findIds(session);
  const findings: Findings = { routes: [], leaks: [], pageErrors: [] };
  const routeRef: RouteRef = { current: "(login)" };

  const browser = await chromium.launch({
    executablePath: process.env.CHROME_PATH,
    args: ["--no-sandbox"],
  });
  try {
    const context = await browser.newContext({
      viewport: { width: 1400, height: 900 },
    });
    const page = await context.newPage();
    watch(context, page, findings, routeRef);

    await page.goto(BASE + "/auth/login");
    await page.getByLabel(/email/i).fill(EMAIL);
    await page.getByLabel(/password/i).fill(PASSWORD);
    await page.getByRole("button", { name: /sign in/i }).click();
    await page.waitForURL((url) => !url.pathname.includes("/auth/login"), {
      timeout: 60000,
    });

    for (const route of AUTHENTICATED_ROUTES(ids)) {
      await visit(page, route, findings, routeRef);
    }

    const anonymousContext = await browser.newContext();
    const anonymousPage = await anonymousContext.newPage();
    watch(anonymousContext, anonymousPage, findings, routeRef);
    for (const route of ANONYMOUS_ROUTES) {
      await visit(anonymousPage, route, findings, routeRef);
    }
  } finally {
    await browser.close();
  }

  const leaks = dedupe([...findings.leaks, ...readProxyLeaks()]);
  const { routes, pageErrors } = findings;
  console.log(JSON.stringify({ routes, leaks, pageErrors }, null, 2));
  const twice = leaks.filter((leak) => leak.problem === PREFIX_TWICE).length;
  const outside = leaks.length - twice;
  if (outside > 0) {
    console.error(`\n${outside} URL(s) left the ${PREFIX} subpath.`);
  }
  if (twice > 0) {
    console.error(`\n${twice} URL(s) carry the ${PREFIX} prefix twice.`);
  }
  if (pageErrors.length > 0) {
    console.error(`\n${pageErrors.length} page error(s) during the crawl.`);
  }
  if (leaks.length > 0 || pageErrors.length > 0) {
    process.exit(1);
  }
  console.log(
    `\nNo URL left the ${PREFIX} subpath or carried it twice, and no page error.`,
  );
}

main().catch((error) => {
  console.error(error);
  process.exit(1);
});
