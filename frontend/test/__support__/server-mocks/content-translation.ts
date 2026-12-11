import fetchMock from "fetch-mock";

import type { DictionaryArray, DictionaryResponse } from "metabase-types/api";

export function setupContentTranslationEndpoints({
  dictionary = [],
  uploadSuccess = true,
  token,
}: {
  dictionary?: DictionaryArray;
  uploadSuccess?: boolean;
  /** When set, requests with another token get an empty dictionary. */
  token?: string;
} = {}) {
  fetchMock.post("path:/api/ee/content-translation/upload-dictionary", () => ({
    success: uploadSuccess,
  }));

  fetchMock.get(
    "express:/api/ee/content-translation/dictionary/:token",
    (call): DictionaryResponse => {
      const url = new URL(call.url);
      const localeCode = url.searchParams.get("locale");
      if (!localeCode) {
        throw new Error("Locale is required");
      }
      if (token != null && url.pathname.split("/").at(-1) !== token) {
        return { data: [] };
      }
      const data: DictionaryResponse["data"] = dictionary
        .filter((row) => row.locale === localeCode)
        .map((row, i) => ({ ...row, id: i }));
      return { data };
    },
  );
}
