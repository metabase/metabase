import { readFileSync } from "fs";
import { join } from "path";

import { load } from "js-yaml";
import { isMatch } from "micromatch";

const FILTERS = join(__dirname, "..", "file-paths.yaml");

type Filter = string | Filter[] | { [changeType: string]: Filter };

// A filter is a list of patterns, and an entry may name the change types it applies to as
// { "added|modified": pattern }. Either way the patterns are what matters here.
const patterns = (value: Filter): string[] => {
  if (typeof value === "string") {
    return [value];
  }
  if (Array.isArray(value)) {
    return value.flatMap(patterns);
  }
  return Object.values(value).flatMap(patterns);
};

describe("file-paths.yaml", () => {
  // js-yaml returns an untyped value, and this repository file defines named path filters.
  const filters = load(readFileSync(FILTERS, "utf8")) as Record<string, Filter>;

  // dorny/paths-filter matches with picomatch, which micromatch wraps, so this asks the same
  // question CI asks of a changed path.
  const matches = (name: string, path: string) =>
    patterns(filters[name]).some((pattern) =>
      isMatch(path, pattern, { dot: true }),
    );

  // dorny/paths-filter ORs the patterns in a filter, so a "!..." entry does not subtract from the
  // other entries - it matches every path they don't, turning the filter permanently on. Excluding
  // a path means writing the exclusion inside one pattern, the way backend_sources keeps
  // ratchet files out with ".clj-kondo/**/!(ratchets.edn)".
  it("never excludes a path with a standalone negation", () => {
    const negated = Object.entries(filters).flatMap(([name, filter]) =>
      patterns(filter)
        .filter((pattern) => pattern.startsWith("!"))
        .map((pattern) => `${name}: ${pattern}`),
    );

    expect(negated).toEqual([]);
  });

  it.each(["backend_sources", "backend_all"])(
    "%s skips a ratchets-only change and still follows the rest of .clj-kondo",
    (name) => {
      expect(matches(name, ".clj-kondo/ratchets.edn")).toBe(false);
      expect(matches(name, ".clj-kondo/ratchets-test.edn")).toBe(false);
      expect(matches(name, ".clj-kondo/config/modules/ratchets.edn")).toBe(
        false,
      );
      expect(matches(name, ".clj-kondo/config.edn")).toBe(true);
      expect(matches(name, ".clj-kondo/config/modules/config.edn")).toBe(true);
    },
  );

  it.each(["frontend", "enterprise/frontend"])(
    "runs only frontend checks for unit specs and test setup under %s",
    (root) => {
      for (const name of ["Widget.unit.spec.tsx", "setup.ts", "setup.tsx"]) {
        const path = `${root}/src/widgets/tests/${name}`;
        expect(matches("frontend_specs", path)).toBe(true);
        expect(matches("frontend_all", path)).toBe(true);
        for (const filter of [
          "build_uberjar",
          "build_embedding_sdk_package",
          "embedding_sdk_components",
          "embedding_sdk_host_sample_apps",
          "e2e_all",
          "frontend_loki_all",
        ]) {
          expect({ filter, matched: matches(filter, path) }).toEqual({
            filter,
            matched: false,
          });
        }
      }
      for (const file of [
        "setup.tsx",
        "tests/fixtures.ts",
        "tests/setup.js",
        "tests/nested/setup.tsx",
      ]) {
        expect(matches("frontend_sources", `${root}/src/widgets/${file}`)).toBe(
          true,
        );
      }
    },
  );

  it("runs CI script tests when the Node version changes", () => {
    expect(matches("ci_scripts", ".nvmrc")).toBe(true);
  });

  it.each([
    "frontend/lint/config.mjs",
    "frontend/lint/oxlint/rule-map.json",
    "frontend/lint/eslint-plugin-metabase/rules/no-module-side-effects.js",
    "frontend/lint/tests/oxlint-config.test.mjs",
  ])(
    "runs frontend checks without forcing full suites when %s changes",
    (file) => {
      expect(matches("frontend_all", file)).toBe(true);
      expect(matches("frontend_unit_infra", file)).toBe(false);
      expect(matches("frontend_loki_infra", file)).toBe(false);
    },
  );

  it.each([
    "frontend/ui-package/package.json",
    "frontend/fonts/Lato/lato-v16-latin-regular.woff2",
    "LICENSE-AGPL.txt",
    "frontend/src/metabase/ui/components/icons/Icon/icons/close.svg",
  ])(
    "selects the UI package check without other jobs in frontend.yml for %s",
    (file) => {
      expect(matches("ui_package", file)).toBe(true);
      for (const filter of [
        "frontend_all",
        "e2e_all",
        "custom_viz_all",
        "ci_scripts",
      ]) {
        expect({ filter, matches: matches(filter, file) }).toEqual({
          filter,
          matches: false,
        });
      }
    },
  );

  it("checks the package when only the Mantine core patch changes", () => {
    const file = "patches/@mantine+core+9.9.1.patch";
    expect(matches("ui_package", file)).toBe(true);
    expect(matches("frontend_all", file)).toBe(false);
  });

  it("checks the package when an included app stylesheet changes", () => {
    expect(
      matches(
        "frontend_all",
        "frontend/src/metabase/css/core/layout.module.css",
      ),
    ).toBe(true);
  });

  it("keeps unrelated app files out of the UI package filter", () => {
    expect(matches("ui_package", "frontend/src/metabase/App.tsx")).toBe(false);
  });

  it("treats frontend/lint/OXLINT.md as a documentation-only change", () => {
    expect(matches("frontend_all", "frontend/lint/OXLINT.md")).toBe(false);
    expect(matches("documentation", "frontend/lint/OXLINT.md")).toBe(true);
  });

  it.each([
    "frontend/lint/module-boundaries.mjs",
    "frontend/lint/shared-tiers.mjs",
  ])("keeps CI script coverage for %s", (file) => {
    expect(matches("ci_scripts", file)).toBe(true);
  });

  it.each([
    "jest.config.js",
    "jest.base.conf.js",
    "jest.esm-packages.js",
    "jest.tz.unit.conf.js",
  ])("runs every frontend unit test when %s changes", (path) => {
    expect(matches("frontend_specs", path)).toBe(true);
    expect(matches("frontend_unit_infra", path)).toBe(true);
  });

  it("runs every frontend unit test when an SDK jest setup file changes", () => {
    expect(
      matches(
        "frontend_unit_infra",
        "frontend/src/embedding-sdk-shared/jest/setup-env.ts",
      ),
    ).toBe(true);
  });

  it.each([
    "jest.config.js",
    "jest.base.conf.js",
    "jest.esm-packages.js",
    ".storybook/story-files.cjs",
    ".github/workflows/loki.yml",
  ])("runs CI script tests when %s changes", (path) => {
    expect(matches("ci_scripts", path)).toBe(true);
  });

  // Every suite's gate calls the same workflow, so a change to it has to reach every suite.
  it.each([
    "backend_all",
    "frontend_all",
    "frontend_loki_all",
    "e2e_all",
    "embedding_sdk_components",
    "embedding_sdk_host_sample_apps",
    "ci_scripts",
  ])("runs %s when the test gate changes", (filter) => {
    expect(matches(filter, ".github/workflows/test.gate.yml")).toBe(true);
  });

  // The build filters replace what used to be an inline condition in run-tests.yml, so what they
  // leave out is the whole point: a diff that changes nothing an artifact ships gets no build.
  it.each([
    "src/metabase/core.clj",
    "frontend/src/metabase/App.tsx",
    "e2e/test/scenarios/question/foo.cy.spec.js",
    // The SDK component and host-app suites boot a Metabase instance, so their CI entry points
    // have to build one.
    ".github/workflows/embedding-sdk.yml",
    "cross-version/test.sh",
    "cross-version/docker-compose.head.yml",
    ".github/scripts/build-cross-version-matrix.js",
    "release/src/cross-version-helpers.ts",
  ])("builds the uberjar for %s", (path) => {
    expect(matches("build_uberjar", path)).toBe(true);
  });

  it.each([
    ".clj-kondo/ratchets.edn",
    "README.md",
    "docs/questions/introduction.md",
    // The SDK type checks read the package artifact, not a running instance.
    "docs/embedding/sdk/introduction.md",
  ])("skips the uberjar for %s", (path) => {
    expect(matches("build_uberjar", path)).toBe(false);
  });

  it.each([
    "enterprise/frontend/src/embedding-sdk-package/index.ts",
    "enterprise/frontend/src/embedding-sdk-package/embedding-sdk-api-extractor.json",
    "docs/embedding/sdk/introduction.md",
    ".github/workflows/embedding-sdk.yml",
  ])("builds the SDK package for %s", (path) => {
    expect(matches("build_embedding_sdk_package", path)).toBe(true);
  });

  it("does not build the SDK package for unrelated documentation", () => {
    expect(
      matches("build_embedding_sdk_package", "docs/questions/introduction.md"),
    ).toBe(false);
  });

  it.each([
    "docs/embedding/guest-embedding.md",
    "frontend/src/metabase/home/components/EmbedHomepage/EmbedHomepage.tsx",
    "bin/verify-doc-links/verify-doc-links.ts",
  ])("checks the in-product docs links when %s changes", (path) => {
    expect(matches("in_product_docs_links", path)).toBe(true);
  });

  it("does not check the in-product docs links for a docs image", () => {
    expect(
      matches("in_product_docs_links", "docs/embedding/images/guest.png"),
    ).toBe(false);
  });

  // The e2e Metabase Track sink lives outside frontend/ and e2e/, so nothing else would pull it
  // into either gate: without these entries a sink-only change runs no tests at all. The e2e gate
  // reaches it through e2e_infra, so a sink-only change also forces a full e2e run.
  it("covers the e2e Metabase Track sink in both the e2e and the frontend unit gates", () => {
    expect(matches("e2e_all", "metaplow/sink.js")).toBe(true);
    expect(matches("e2e_infra", "metaplow/sink.js")).toBe(true);
    expect(matches("frontend_specs", "metaplow/sink.unit.spec.js")).toBe(true);
  });

  it.each([
    "e2e/support/ci_conductor.ts",
    "e2e/support/ci_conductor.unit.spec.ts",
    "e2e/coverage/manifest.unit.spec.js",
  ])("runs the frontend unit tests when %s changes", (path) => {
    expect(matches("frontend_specs", path)).toBe(true);
  });

  // e2e-containers.unit.spec.ts asserts over these, and it runs in the ci-scripts suite.
  it.each([
    ".github/workflows/e2e-test.yml",
    ".github/workflows/embedding-sdk-component-tests.yml",
    ".github/actions/e2e-prepare-containers/action.yml",
    "metaplow/docker-compose.yml",
    "deps.edn",
  ])("runs the CI script tests for %s, which a spec asserts over", (path) => {
    expect(matches("ci_scripts", path)).toBe(true);
  });

  it("runs the ratchet check on the ratchets file", () => {
    expect(matches("project_ratchet_checks", ".clj-kondo/ratchets.edn")).toBe(
      true,
    );
    expect(
      matches("project_ratchet_checks", ".clj-kondo/ratchets-test.edn"),
    ).toBe(true);
    expect(
      matches(
        "project_ratchet_checks",
        ".clj-kondo/config/modules/ratchets.edn",
      ),
    ).toBe(true);
  });

  it.each([
    ".clj-kondo/config/modules/config.edn",
    ".clj-kondo/src/hooks/common/modules.clj",
    ".github/CODEOWNERS",
    ".github/team.json",
    "mage/src/mage/modules.clj",
  ])("checks the generated CODEOWNERS block when %s changes", (path) => {
    expect(matches("project_codeowners_checks", path)).toBe(true);
  });

  it.each(["src/metabase/search/core.clj", "dev/src/dev/module_explorer.clj"])(
    "does not check the CODEOWNERS block when %s changes",
    (path) => {
      expect(matches("project_codeowners_checks", path)).toBe(false);
    },
  );

  it.each([
    "loki.config.js",
    ".storybook/story-files.cjs",
    ".storybook/preview.tsx",
    ".loki/reference/chrome.laptop-Button.png",
    ".github/workflows/loki.yml",
    ".github/workflows/run-tests.yml",
    ".github/actions/prepare-frontend/action.yml",
    "frontend/build/shared/rspack/css-config.js",
    "frontend/test/__support__/custom-viz-fixtures/calendar-heatmap/index.js",
    "patches/@loki+browser+0.35.0.patch",
    "frontend/src/metabase/css/index.module.css",
    "frontend/src/metabase/css/core/base.module.css",
    "frontend/fonts/Lato/lato-v16-latin-regular.woff2",
    "resources/frontend_client/app/assets/img/no_results.svg",
    "frontend/src/metabase/ui/components/icons/Icon/icons/warning.svg",
    "enterprise/frontend/src/metabase-enterprise/google_drive/database-error.svg",
  ])("runs all Loki stories when %s changes", (file) => {
    expect(matches("frontend_loki_all", file)).toBe(true);
    expect(matches("frontend_loki_infra", file)).toBe(true);
  });

  it.each([
    "frontend/src/metabase/ui/Button.stories.tsx",
    "frontend/src/metabase/ui/components/feedback/Alert/Alert.module.css",
    "frontend/build/embedding-sdk/rspack.config.js",
  ])("allows a change to %s to narrow the Loki run", (file) => {
    expect(matches("frontend_loki_all", file)).toBe(true);
    expect(matches("frontend_loki_infra", file)).toBe(false);
  });

  it.each([
    ".github/workflows/frontend.yml",
    "frontend/test/metabase/scenarios/Button.unit.spec.tsx",
  ])("does not run Loki stories when %s changes", (file) => {
    expect(matches("frontend_loki_all", file)).toBe(false);
  });

  it.each([
    "e2e/support/cypress.config.js",
    "e2e/test/scenarios/shared-helper.js",
    "e2e/runner/read-spec-paths.js",
    ".github/workflows/e2e-test.yml",
    ".github/workflows/run-tests.yml",
    ".github/actions/prepare-cypress/action.yml",
    ".github/scripts/build-e2e-matrix.ts",
    ".github/file-paths.yaml",
    "frontend/build/shared/esbuild/side-effect-free-modules-plugin.js",
    "rspack.main.config.js",
    "bun.lock",
    "snowplow/events/event.yaml",
    "patches/@cypress+grep+6.0.0.patch",
  ])("runs all E2E specs when %s changes", (file) => {
    expect(matches("e2e_all", file)).toBe(true);
    expect(matches("e2e_infra", file)).toBe(true);
  });

  it.each(["js", "jsx", "ts", "tsx"])(
    "allows changes to .cy.spec.%s files to narrow E2E",
    (extension) => {
      expect(
        matches("e2e_infra", `e2e/test/scenarios/a.cy.spec.${extension}`),
      ).toBe(false);
    },
  );

  it.each([
    ".github/workflows/e2e-test.yml",
    ".github/workflows/e2e-tests.yml",
    ".github/workflows/e2e-matrix-builder.yml",
    "e2e/runner/read-spec-paths.js",
    "e2e/support/cypress.config.js",
  ])("runs CI-script tests when %s changes", (file) => {
    expect(matches("ci_scripts", file)).toBe(true);
  });

  it.each(["locales/translations.pin"])(
    "only lints i18n when %s changes",
    (file) => {
      const matched = Object.keys(filters).filter((name) =>
        matches(name, file),
      );
      expect(matched).toEqual(["all_changed", "i18n"]);
    },
  );

  it("runs the module cycles test when a cluster is named", () => {
    expect(
      matches(
        "project_backend_checks",
        ".clj-kondo/config/modules/cycle-clusters.edn",
      ),
    ).toBe(true);
  });

  it.each([
    "bb.edn",
    "bin/mage",
    "deps.edn",
    "mage/src/mage/modules.clj",
    "mage/test/mage/module_explorer_state_test.js",
    ".clj-kondo/config/modules/config.edn",
    ".clj-kondo/ratchets.edn",
    "src/metabase/queries/core.clj",
    "resources/migrations/001_update_migrations.yaml",
    ".github/workflows/backend.yml",
    ".github/CODEOWNERS",
  ])("runs the Mage tests when %s changes", (file) => {
    expect(matches("mage_tests", file)).toBe(true);
  });

  it.each([
    "frontend/src/metabase/App.tsx",
    "docs/README.md",
    "e2e/test/scenarios/a.cy.spec.ts",
  ])("skips the Mage tests when only %s changes", (file) => {
    expect(matches("mage_tests", file)).toBe(false);
  });

  it.each([
    ".github/actions/create-backport/kondo-ratchets.sh",
    ".github/actions/create-backport/create-backport-test.sh",
  ])("lints and tests %s", (file) => {
    expect(matches("ci_scripts", file)).toBe(true);
  });

  it.each([
    "deps.edn",
    "modules/drivers/deps.edn",
    "modules/embedder/deps.edn",
  ])("matches backend_deps when %s changes", (file) => {
    expect(matches("backend_deps", file)).toBe(true);
  });

  it.each([
    "src/metabase/api/card.clj",
    "modules/drivers/oracle/deps.edn",
    "bin/lint-migrations-file/deps.edn",
  ])("does not match backend_deps when %s changes", (file) => {
    expect(matches("backend_deps", file)).toBe(false);
  });

  it.each([
    ["src/metabase/driver.clj", ["driver_all_versions"]],
    ["src/metabase/driver/postgres.clj", ["driver_all_versions"]],
    ["src/metabase/driver/sql_jdbc/execute.clj", ["driver_all_versions"]],
    ["modules/drivers/oracle/deps.edn", ["driver_all_versions"]],
    ["modules/drivers/hive-like/deps.edn", ["driver_all_versions"]],
    ["test/metabase/driver/h2_test.clj", ["driver_all_versions"]],
    [
      "test/metabase/driver/postgres/workspace_test.clj",
      ["driver_all_versions"],
    ],
    ["test/metabase/test/data/mysql.clj", ["driver_all_versions"]],
    ["deps.edn", ["backend_deps", "driver_all_versions"]],
    ["modules/drivers/deps.edn", ["backend_deps", "driver_all_versions"]],
    ["modules/embedder/deps.edn", ["backend_deps", "driver_all_versions"]],
    ["src/metabase/api/card.clj", []],
    ["src/metabase/app_db/liquibase/mysql.clj", []],
  ])("selects the DB version filters for %s", (file, expected) => {
    const versionFilters = ["backend_deps", "driver_all_versions"];
    expect(
      versionFilters.filter((name) => name in filters && matches(name, file)),
    ).toEqual(expected);
  });

  it("runs host-app tests, required builds, and CI-script tests when run-host-app-e2e action changes", () => {
    const file = ".github/actions/run-host-app-e2e/action.yml";
    expect(matches("embedding_sdk_host_sample_apps", file)).toBe(true);
    expect(matches("build_uberjar", file)).toBe(true);
    expect(matches("build_embedding_sdk_package", file)).toBe(true);
    expect(matches("ci_scripts", file)).toBe(true);
  });
});
