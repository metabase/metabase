import type { LocaleDataWithLanguage } from "./i18n";
import { createLocaleCatalogLoader } from "./locale-catalog-script-loader";

const FILENAME = "locale-pt_BR-json.01234567.js";
const FILENAMES = { pt_BR: FILENAME };
const CATALOG: LocaleDataWithLanguage = {
  headers: { language: "pt-br", "plural-forms": "nplurals=2; plural=(n > 1);" },
  translations: { "": { Hello: { msgid: "Hello", msgstr: ["Olá"] } } },
};

function setCatalog() {
  globalThis.__METABASE_LOCALE_CATALOGS__ = { [FILENAME]: CATALOG };
}

function getScript() {
  const scripts = document.head.querySelectorAll("script");
  expect(scripts).toHaveLength(1);
  return scripts[0];
}

afterEach(() => {
  delete globalThis.__METABASE_LOCALE_CATALOGS__;
  delete globalThis.__METABASE_LOCALE_CATALOG_LOADS__;
  Reflect.deleteProperty(globalThis, "__webpack_public_path__");
  document.head
    .querySelectorAll("script, base")
    .forEach((element) => element.remove());
});

it("reuses the preloaded catalog without injecting a script", async () => {
  setCatalog();
  const loadLocale = createLocaleCatalogLoader(FILENAMES, "");

  await expect(loadLocale("pt-BR")).resolves.toBe(CATALOG);
  expect(document.head.querySelectorAll("script")).toHaveLength(0);
});

it.each([
  ["https://example.com/", "app/dist/", "", "https://example.com/app/dist/"],
  [
    "https://example.com/metabase/",
    "app/dist/",
    "",
    "https://example.com/metabase/app/dist/",
  ],
  [
    "https://host.example.com/",
    "https://bi.example.com/mb/app/embedding-sdk/",
    "../dist/",
    "https://bi.example.com/mb/app/dist/",
  ],
  [
    "https://example.com/",
    "http://localhost:8080/app/dist/",
    "",
    "http://localhost:8080/app/dist/",
  ],
  [
    "about:srcdoc",
    "https://bi.example.com/mb/app/dist/",
    "",
    "https://bi.example.com/mb/app/dist/",
  ],
])(
  "loads a classic script using base %s and public path %s",
  async (baseURI, publicPath, prefix, expected) => {
    const base = document.createElement("base");
    base.href = baseURI;
    document.head.append(base);
    Reflect.set(globalThis, "__webpack_public_path__", publicPath);
    const loadLocale = createLocaleCatalogLoader(FILENAMES, prefix);
    const result = loadLocale("pt-BR");

    const script = getScript();
    expect(script.src).toBe(expected + FILENAME);
    expect(script.async).toBe(true);
    expect(script.type).toBe("");
    expect(script).not.toHaveAttribute("crossorigin");
    setCatalog();
    script.dispatchEvent(new Event("load"));
    await expect(result).resolves.toBe(CATALOG);
  },
);

it("deduplicates concurrent app and SDK calls for the same catalog", async () => {
  Reflect.set(
    globalThis,
    "__webpack_public_path__",
    "https://bi.example.com/mb/app/dist/",
  );
  const loadForApp = createLocaleCatalogLoader(FILENAMES, "");
  const loadForSdk = createLocaleCatalogLoader(FILENAMES, "../dist/");
  const appResult = loadForApp("pt-BR");
  const sdkResult = loadForSdk("pt_BR");

  const script = getScript();
  setCatalog();
  script.dispatchEvent(new Event("load"));
  await expect(Promise.all([appResult, sdkResult])).resolves.toEqual([
    CATALOG,
    CATALOG,
  ]);
});

it.each(["error", "load"])(
  "cleans up and retries on %s without a registered catalog",
  async (event) => {
    Reflect.set(
      globalThis,
      "__webpack_public_path__",
      "https://bi.example.com/app/dist/",
    );
    const loadLocale = createLocaleCatalogLoader(FILENAMES, "");
    const first = loadLocale("pt-BR");
    const failedScript = getScript();
    failedScript.dispatchEvent(new Event(event));
    await expect(first).rejects.toThrow(
      `Failed to load locale catalog: ${FILENAME}`,
    );
    expect(failedScript.isConnected).toBe(false);

    const retry = loadLocale("pt-BR");
    const retryScript = getScript();
    expect(retryScript).not.toBe(failedScript);
    setCatalog();
    retryScript.dispatchEvent(new Event("load"));
    await expect(retry).resolves.toBe(CATALOG);
  },
);

it("rejects unknown locales without injecting a script", async () => {
  const loadLocale = createLocaleCatalogLoader(FILENAMES, "");
  await expect(loadLocale("xx")).rejects.toThrow("Unknown locale catalog: xx");
  expect(document.head.querySelectorAll("script")).toHaveLength(0);
});
