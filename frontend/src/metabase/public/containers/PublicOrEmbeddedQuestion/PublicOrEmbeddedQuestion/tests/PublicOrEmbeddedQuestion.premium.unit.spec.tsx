import userEvent from "@testing-library/user-event";

import { setupLastDownloadFormatEndpoints } from "__support__/server-mocks";
import { getIcon, queryIcon, screen, within } from "__support__/ui";
import * as localization from "metabase/utils/localization";
import { createMockTokenFeatures } from "metabase-types/api/mocks";

import { type SetupOpts, setup } from "./setup";

const loadLocalizationSpy = jest.spyOn(localization, "loadLocalization");

const FAKE_UUID = "123456";

const QUESTION_NAME = "Public question";

function setupPremium(opts?: Partial<SetupOpts>) {
  return setup({
    tokenFeatures: createMockTokenFeatures({ whitelabel: true }),
    enterprisePlugins: ["whitelabel"],
    questionName: QUESTION_NAME,
    uuid: FAKE_UUID,
    ...opts,
  });
}

describe("PublicOrEmbeddedQuestion", () => {
  beforeEach(() => {
    loadLocalizationSpy.mockClear();
    setupLastDownloadFormatEndpoints();
  });

  describe("downloads flag", () => {
    it("should allow downloading the results when downloads are enabled", async () => {
      await setupPremium({ hash: { downloads: "true" } });

      await userEvent.click(getIcon("download"));

      expect(
        within(screen.getByRole("dialog")).getByRole("heading", {
          name: /download/i,
        }),
      ).toBeInTheDocument();
    });

    it("should allow downloading the results with #downloads=results", async () => {
      await setupPremium({
        hash: { downloads: "results" },
        enterprisePlugins: ["resource_downloads"],
      });

      expect(
        screen.getByRole("button", { name: "Download results" }),
      ).toBeInTheDocument();
    });

    it("should not allow downloading results when downloads are disabled", async () => {
      await setupPremium({
        hash: { downloads: "false" },
        enterprisePlugins: ["resource_downloads"],
      });

      expect(queryIcon("download")).not.toBeInTheDocument();
    });
  });

  describe("locale hash parameter on static embeds (metabase#50182)", () => {
    afterEach(async () => {
      await localization.loadLocalization("en");
    });

    it('should set the locale to "en" by default', async () => {
      await setupPremium();

      expect(
        await screen.findByRole("button", { name: "Download results" }),
      ).toBeInTheDocument();
    });

    it('should set the locale to "ko"', async () => {
      const expectedLocale = "ko";
      await setupPremium({ hash: { locale: expectedLocale } });

      await userEvent.hover(getIcon("download"));

      expect(loadLocalizationSpy).toHaveBeenCalledWith(expectedLocale);
    });

    it("should fall back to the language of a locale that has no catalogue", async () => {
      // there is no de_CH catalogue among the available locales, only de
      await setupPremium({
        hash: { locale: "de-CH" },
      });

      expect(loadLocalizationSpy).toHaveBeenCalledWith("de");
      expect(loadLocalizationSpy).not.toHaveBeenCalledWith("de-CH");
      // the de fixture catalogue marks its translations with a "[de]" prefix
      expect(
        await screen.findByRole("button", { name: "[de] Download results" }),
      ).toBeInTheDocument();
    });
  });
});
