import type { LocaleDataWithLanguage } from "./i18n";

// Rspack resolves this against the current bundle's runtime, not the host page.
declare let __webpack_public_path__: string;

declare global {
  var __METABASE_LOCALE_CATALOGS__:
    | Record<string, LocaleDataWithLanguage | undefined>
    | undefined;
  var __METABASE_LOCALE_CATALOG_LOADS__:
    | Map<string, Promise<LocaleDataWithLanguage>>
    | undefined;
}

export function createLocaleCatalogLoader(
  filenames: Record<string, string>,
  basePrefix: string,
) {
  return async (locale: string): Promise<LocaleDataWithLanguage> => {
    const normalized = locale.replace(/-/g, "_");
    if (!Object.hasOwn(filenames, normalized)) {
      throw new Error(`Unknown locale catalog: ${locale}`);
    }
    const filename = filenames[normalized];
    const catalog = globalThis.__METABASE_LOCALE_CATALOGS__?.[filename];
    if (catalog) {
      return catalog;
    }

    const loads = (globalThis.__METABASE_LOCALE_CATALOG_LOADS__ ??= new Map<
      string,
      Promise<LocaleDataWithLanguage>
    >());
    const pending = loads.get(filename);
    if (pending) {
      return pending;
    }

    const script = document.createElement("script");
    script.async = true;
    script.src = new URL(
      basePrefix + filename,
      new URL(__webpack_public_path__ || "", document.baseURI),
    ).href;
    const load = new Promise<LocaleDataWithLanguage>((resolve, reject) => {
      const fail = () =>
        reject(new Error(`Failed to load locale catalog: ${filename}`));
      script.onerror = fail;
      script.onload = () => {
        const catalog = globalThis.__METABASE_LOCALE_CATALOGS__?.[filename];
        if (catalog) {
          resolve(catalog);
        } else {
          fail();
        }
      };
      document.head.append(script);
    }).finally(() => {
      script.remove();
      loads.delete(filename);
    });
    loads.set(filename, load);
    return load;
  };
}
