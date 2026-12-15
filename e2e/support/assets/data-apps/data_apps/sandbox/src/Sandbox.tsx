import { useEffect, useState } from "react";

import { describeError } from "./utils";

const SANDBOX_ALLOWED_URL = "https://allowed.data-app.test/ping";
const SANDBOX_BLOCKED_URL = "https://blocked.data-app.test/ping";

type Probe = { id: string; run: () => void };

// Runs `run` on an element appended to the body, then removes it.
function withElement<T extends HTMLElement>(
  element: T,
  run: (element: T) => void,
) {
  document.body.appendChild(element);

  try {
    run(element);
  } finally {
    element.remove();
  }
}

function makeLink() {
  const link = document.createElement("a");
  link.href = "#sandbox-link";

  return link;
}

function makeForm() {
  const form = document.createElement("form");
  form.addEventListener("submit", (event) => event.preventDefault());

  return form;
}

const BLOCKED_PROBES: Probe[] = [
  { id: "script", run: () => document.createElement("script") },
  { id: "window-open", run: () => window.open("https://blocked.test") },
  { id: "alert", run: () => window.alert("x") },
  { id: "history", run: () => window.history.pushState({}, "", "/x") },
  {
    id: "paste-listener",
    run: () => document.addEventListener("paste", () => {}),
  },
  { id: "websocket", run: () => new WebSocket("wss://blocked.test") },
  {
    id: "sendbeacon",
    run: () => navigator.sendBeacon("https://blocked.test"),
  },
  {
    id: "link-click",
    run: () => withElement(makeLink(), (link) => link.click()),
  },
  {
    id: "clipboardchange-listener",
    run: () =>
      navigator.clipboard.addEventListener("clipboardchange", () => {}),
  },
];

// Overlay libraries listen for keys on the app's own document and window, and
// their key handlers click, submit forms, copy and use constructed stylesheets.
const ALLOWED_PROBES: Probe[] = [
  {
    id: "keydown-listener",
    run: () => document.addEventListener("keydown", () => {}),
  },
  {
    id: "composition-listener",
    run: () => window.addEventListener("compositionstart", () => {}),
  },
  {
    id: "click",
    run: () =>
      withElement(document.createElement("button"), (button) => button.click()),
  },
  {
    id: "request-submit",
    run: () => withElement(makeForm(), (form) => form.requestSubmit()),
  },
  {
    id: "adopted-stylesheets",
    run: () => {
      const sheet = new CSSStyleSheet();
      sheet.replaceSync("");

      const sheets = document.adoptedStyleSheets;
      document.adoptedStyleSheets = [...sheets, sheet];
      document.adoptedStyleSheets = sheets;
    },
  },
  {
    id: "clipboard-getter",
    run: () => {
      if (!navigator.clipboard) {
        throw new Error("navigator.clipboard is missing");
      }
    },
  },
];

const PROBES = [...BLOCKED_PROBES, ...ALLOWED_PROBES];

export function Sandbox() {
  const [probeResults, setProbeResults] = useState<Record<string, string>>({});
  const [innerHtml, setInnerHtml] = useState("pending");
  const [blockedFetch, setBlockedFetch] = useState("pending");
  const [allowedFetch, setAllowedFetch] = useState("pending");
  const [blockedXhr, setBlockedXhr] = useState("pending");
  const [allowedXhr, setAllowedXhr] = useState("pending");

  useEffect(() => {
    const results: Record<string, string> = {};
    for (const probe of PROBES) {
      try {
        probe.run();
        results[probe.id] = "not blocked";
      } catch {
        results[probe.id] = "blocked";
      }
    }
    setProbeResults(results);

    // `innerHTML` is distorted through DOMPurify, which strips <script>.
    try {
      const el = document.createElement("div");
      el.innerHTML = "<script>window.x=1</script><b>ok</b>";
      setInnerHtml(el.querySelector("script") ? "not stripped" : "stripped");
    } catch (err) {
      setInnerHtml(`threw: ${describeError(err)}`);
    }

    fetch(SANDBOX_BLOCKED_URL)
      .then((res) => setBlockedFetch(`ok: ${res.status}`))
      .catch((err) => setBlockedFetch(`blocked: ${describeError(err)}`));

    fetch(SANDBOX_ALLOWED_URL)
      .then((res) => setAllowedFetch(`ok: ${res.status}`))
      .catch((err) => setAllowedFetch(`blocked: ${describeError(err)}`));

    try {
      const xhr = new XMLHttpRequest();
      xhr.open("GET", SANDBOX_BLOCKED_URL);
      setBlockedXhr("not blocked");
    } catch (err) {
      setBlockedXhr(`blocked: ${describeError(err)}`);
    }

    const xhr = new XMLHttpRequest();
    xhr.addEventListener("load", () => setAllowedXhr(`ok: ${xhr.status}`));
    xhr.addEventListener("error", () => setAllowedXhr("blocked: error"));
    try {
      xhr.open("GET", SANDBOX_ALLOWED_URL);
      xhr.send();
    } catch (err) {
      setAllowedXhr(`blocked: ${describeError(err)}`);
    }
  }, []);

  return (
    <div data-testid="data-app-sandbox" style={{ padding: 24 }}>
      <h1 style={{ margin: "0 0 16px" }}>Sandbox</h1>
      {PROBES.map((probe) => (
        <div key={probe.id} data-testid={`probe-${probe.id}`}>
          {probeResults[probe.id] ?? "pending"}
        </div>
      ))}
      <div data-testid="probe-innerhtml">{innerHtml}</div>
      <div data-testid="blocked-fetch-result">{blockedFetch}</div>
      <div data-testid="allowed-fetch-result">{allowedFetch}</div>
      <div data-testid="blocked-xhr-result">{blockedXhr}</div>
      <div data-testid="allowed-xhr-result">{allowedXhr}</div>
    </div>
  );
}
