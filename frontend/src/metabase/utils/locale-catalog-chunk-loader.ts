import type { LocaleDataWithLanguage } from "./i18n";

// Storybook, Jest, and Cypress component tests use this loader as written.
export function loadLocaleCatalog(
  locale: string,
): Promise<LocaleDataWithLanguage> {
  return import(
    /* webpackChunkName: "locale-[request]" */
    `locales/${locale.replace(/-/g, "_")}.json`
  ).then((module: { default: LocaleDataWithLanguage }) => module.default);
}
