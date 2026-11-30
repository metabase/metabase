/**
 * @fileoverview ESLint plugin for Metabase-specific linting rules
 */

module.exports = {
  meta: {
    name: "eslint-plugin-metabase",
    version: "1.0.0",
  },
  rules: {
    "enforce-module-public-api": require("./rules/enforce-module-public-api"),
    "jtag-missing-key": require("./rules/jtag-missing-key"),
    "no-base-api-access": require("./rules/no-base-api-access"),
    "no-color-literals": require("./rules/no-color-literals"),
    "no-fixed-legacy-icon": require("./rules/no-fixed-legacy-icon"),
    "no-direct-helper-import": require("./rules/no-direct-helper-import"),
    "no-external-references-for-sdk-package-code": require("./rules/no-external-references-for-sdk-package-code"),
    "no-literal-metabase-strings": require("./rules/no-literal-metabase-strings"),
    "no-locale-with-intl-functions": require("./rules/no-locale-with-intl-functions"),
    "no-module-side-effects": require("./rules/no-module-side-effects"),
    "no-unconditional-metabase-links-render": require("./rules/no-unconditional-metabase-links-render"),
    "no-unordered-test-helpers": require("./rules/no-unordered-test-helpers"),
    "no-unsafe-element-filtering": require("./rules/no-unsafe-element-filtering"),
    "no-unscoped-text-selectors": require("./rules/no-unscoped-text-selectors"),
    "no-analytics-import-outside-analytics-files": require("./rules/no-analytics-import-outside-analytics-files"),
    "no-plugin-slot-outside-plugins-files": require("./rules/no-plugin-slot-outside-plugins-files"),
    "no-unjustified-type-casts": require("./rules/no-unjustified-type-casts"),
    "valid-theme-tokens": require("./rules/valid-theme-tokens"),
    "no-module-level-memoize": require("./rules/no-module-level-memoize"),
    "no-direct-memoize-import": require("./rules/no-direct-memoize-import"),
  },
};
