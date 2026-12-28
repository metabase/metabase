import type { MantineTheme } from "metabase/ui";
import { getBaseColorsForThemeDefinitionOnly } from "metabase/ui/colors/constants/base-colors";

import {
  getMetabaseCssVariables,
  getMetabaseSdkCssVariables,
  getThemeSpecificCssVariables,
} from "./css-variables";

const baseColors = getBaseColorsForThemeDefinitionOnly();

// `text-brand` is defined off `brand[50]`, so it is dynamic or Ocean depending on
// whether a brand color is in play.
const TEXT_BRAND_RAMP = baseColors.brand[50];
const TEXT_BRAND_OCEAN = baseColors.ocean[50];

const createSdkTheme = (colors: Record<string, string>) =>
  // The helpers under test read only these fields off the theme, so a stub carrying
  // them stands in for a full Mantine theme.
  ({
    fontFamilyMonospace: "monospace",
    fn: {
      themeColor: (name: string) => colors[name] ?? "#ffffff",
    },
    other: {},
  }) as MantineTheme;

describe("saved gauge colors", () => {
  it.each([
    ["error", "feedback-negative"],
    ["warning", "feedback-warning"],
    ["success", "feedback-positive"],
  ])(
    "resolves the legacy %s variable in the app and SDK",
    (legacy, current) => {
      const theme = createSdkTheme({});
      const styles = [
        getMetabaseCssVariables({ theme }),
        getMetabaseSdkCssVariables({ theme, font: "Lato" }),
      ];

      for (const css of styles) {
        expect(css).toContain(
          `--mb-color-${legacy}: var(--mb-color-${current});`,
        );
        expect(css).toContain(`--mb-color-${current}:`);
      }
    },
  );
});

describe("getThemeSpecificCssVariables", () => {
  it("returns the correct CSS variables", () => {
    // Unjustified type cast. FIXME
    const theme = {
      other: {
        dashboard: {
          backgroundColor: "red",
          card: {
            backgroundColor: "purple",
          },
        },
      },
    } as MantineTheme;

    const styles = getThemeSpecificCssVariables(theme);

    expect(styles).toContain("--mb-color-bg-dashboard: red;");
    expect(styles).toContain("--mb-color-bg-dashboard-card: purple;");
  });
});

describe("getMetabaseSdkCssVariables", () => {
  it("keeps the brand ramp dynamic when forceDynamicBrandRamp is set", () => {
    const styles = getMetabaseSdkCssVariables({
      theme: createSdkTheme({ "core-brand": "#DF75E9" }),
      font: "Lato",
      forceDynamicBrandRamp: true,
    });

    expect(styles).toContain(`--mb-color-text-brand: ${TEXT_BRAND_RAMP};`);
    expect(styles).not.toContain(`--mb-color-text-brand: ${TEXT_BRAND_OCEAN};`);
  });

  it("replaces the brand ramp with Ocean when forceDynamicBrandRamp is not set", () => {
    const styles = getMetabaseSdkCssVariables({
      theme: createSdkTheme({}),
      font: "Lato",
    });

    expect(styles).toContain(`--mb-color-text-brand: ${TEXT_BRAND_OCEAN};`);
  });
});
