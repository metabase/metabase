import { msgid, ngettext } from "ttag";

import { dayjs } from "metabase/dayjs";

import { type LocaleDataWithLanguage, setLocalization } from "./i18n";

function setup(language: string) {
  setLocalization({
    headers: { language, "plural-forms": "nplurals=2; plural=(n != 1);" },
    translations: { "": {} },
  });
}

describe("setLocalization", () => {
  it("should preserve latin numbers when formatting dates in 'ar' locale", () => {
    setup("ar");
    const date = dayjs.utc("2023-10-12T21:07:33.476Z");

    expect(date.format("MMMM D, YYYY, h:mm A")).toBe("أكتوبر 12، 2023، 9:07 م");
  });

  it("should preserve latin numbers when formatting dates in 'ar-sa' locale", () => {
    setup("ar-sa");
    const date = dayjs.utc("2023-10-12T21:07:33.476Z");

    expect(date.format("MMMM D, YYYY, h:mm A")).toBe("أكتوبر 12، 2023، 9:07 م");
  });

  it("should preserve latin numbers in the 'en' locale", () => {
    setup("en");
    const date = dayjs.utc("2023-10-12T21:07:33.476Z");

    expect(date.format("MMMM D, YYYY, h:mm A")).toBe(
      "October 12, 2023, 9:07 PM",
    );
  });

  it("should restore msgids in every context, not just the default one (metabase#77700)", () => {
    // Entries in the locale artifact carry no `msgid`, but ttag's addLocale requires one on every
    // entry in every context — a single entry without it throws and breaks the whole locale.
    const context =
      "Date granularity option, distinct from the pluralized unit";
    const translations: Record<
      string,
      Record<
        string,
        { msgid?: string; msgid_plural?: string; msgstr: string[] }
      >
    > = {
      "": { Year: { msgid_plural: "Years", msgstr: ["Año", "Años"] } },
      [context]: { Year: { msgstr: ["Año"] } },
    };
    const localeData: LocaleDataWithLanguage = {
      headers: {
        language: "es",
        "plural-forms": "nplurals=2; plural=(n != 1);",
      },
      translations,
    };

    expect(() => setLocalization(localeData)).not.toThrow();
    expect(translations[""].Year.msgid).toBe("Year");
    expect(translations[context].Year.msgid).toBe("Year");
  });

  it("should pick plural forms by the catalogue's Plural-Forms header (metabase#89102)", () => {
    // Slovenian catalogues list forms as one, two, few, other (their header's order). The rule ttag
    // bundles for "sl" puts other first, which shifted every form by one.
    setLocalization({
      headers: {
        language: "sl",
        "plural-forms":
          "nplurals=4; plural=n%100==1 ? 0 : n%100==2 ? 1 : n%100==3 || n%100==4 ? 2 : 3;",
      },
      translations: {
        "": {
          "${ 0 } row": {
            msgid_plural: "${ 0 } rows",
            msgstr: [
              "${ 0 } vrstica",
              "${ 0 } vrstici",
              "${ 0 } vrstice",
              "${ 0 } vrstic",
            ],
          },
        },
      },
    } as LocaleDataWithLanguage);

    const rows = (n: number) => ngettext(msgid`${n} row`, `${n} rows`, n);
    expect([1, 2, 3, 4, 5, 19, 101, 102].map(rows)).toEqual([
      "1 vrstica",
      "2 vrstici",
      "3 vrstice",
      "4 vrstice",
      "5 vrstic",
      "19 vrstic",
      "101 vrstica",
      "102 vrstici",
    ]);
  });
});
