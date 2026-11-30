import fs from "fs";
import path from "path";

import { setupEnterprisePlugins } from "__support__/enterprise";
import { collectRouteChunks } from "__support__/route-chunks";
import { createMockSettingsState, createMockState } from "__support__/state";
import { getTestStoreAndWrapper } from "__support__/ui";
import { PLUGIN_IS_EE_BUILD, reinitialize } from "metabase/plugins";
import { getRoutes } from "metabase/routes";
import MetabaseSettings from "metabase/utils/settings";
import { createMockTokenFeatures } from "metabase-types/api/mocks";

import { readRoutes } from "../../build/shared/rspack/routes";

/**
 * The route preload manifest is derived by reading source, because a
 * production build has no module environment to run the tree in. Reading
 * source can only miss an idiom it has not been taught, and a missing route is
 * invisible, so each edition's reading is checked against the tree that
 * edition's bundle builds.
 *
 * One built tree per edition is ground truth, because:
 *
 * - Within an edition the tree does not depend on configuration
 *   (`routes.tree.unit.spec.tsx` enforces it).
 * - A gated route carries both of its pages as properties, so one tree exposes
 *   the chunks of every feature state.
 * - A lazy module cannot add tree shape: react-router ignores `path`, `index`
 *   and `children` returned from `route.lazy()`, and the one
 *   `createBrowserRouter` call never passes `patchRoutesOnNavigation`, the only
 *   API that adds routes after the build (asserted below).
 */

type Edition = "oss" | "ee";

const builtTree = (edition: Edition) => {
  const tokenFeatures = createMockTokenFeatures();
  MetabaseSettings.set("token-features", tokenFeatures);
  reinitialize();
  PLUGIN_IS_EE_BUILD.isEEBuild = () => edition === "ee";
  if (edition === "ee") {
    setupEnterprisePlugins();
  }

  const { store } = getTestStoreAndWrapper({
    initialRoute: "/",
    storeInitialState: createMockState({
      settings: createMockSettingsState({ "token-features": tokenFeatures }),
    }),
  });

  return collectRouteChunks(getRoutes(store));
};

const key = ({ pattern, chunks }: { pattern: string; chunks: string[] }) =>
  `${pattern} -> ${[...chunks].sort().join("+")}`;

const manifestOf = (routes: { pattern: string; chunks: string[] }[]) =>
  [...new Set(routes.map(key))].sort();

describe.each<Edition>(["oss", "ee"])(
  "the route preload manifest of the %s bundle",
  (edition) => {
    const executed = builtTree(edition);
    const read = readRoutes(process.cwd(), edition);

    it("reads the same routes and chunks from source as the built tree holds", () => {
      const fromSource = manifestOf(
        read.routes.filter((route) => route.chunk !== null),
      );

      expect(fromSource).toEqual(manifestOf(executed.routes));
    });

    /**
     * A route the reader drops leaves a note naming the construct it could not
     * follow. An empty set means the equality above compared the full tree
     * rather than the part the reader understood.
     */
    it("follows every route idiom", () => {
      const idioms = [
        ...new Set(read.notes.map(({ why, what }) => `${why}: ${what}`)),
      ].sort();

      expect(idioms).toEqual([]);
    });

    it("leaves no page in a chunk nothing can name", () => {
      expect(executed.unnamed.map((route) => route.pattern)).toEqual([]);
    });

    /**
     * Reading source reports every route, not only the ones that load a
     * chunk, so a caller can ask what parameters a URL takes.
     */
    it("reads the parameters a URL takes", () => {
      const withParams = read.routes.filter((route) => route.params.length > 0);

      expect(withParams.length).toBeGreaterThan(50);
    });
  },
);

describe("the route preload manifest's editions", () => {
  /**
   * The bundles differ, so a manifest from one does not describe the other.
   * This keeps the edition argument from turning into a no-op.
   */
  it("differ between the bundles", () => {
    const keysOf = (edition: Edition) =>
      manifestOf(
        readRoutes(process.cwd(), edition).routes.filter(
          (route) => route.chunk !== null,
        ),
      );

    expect(keysOf("oss")).not.toEqual(keysOf("ee"));
  });

  it("refuses a missing edition", () => {
    // @ts-expect-error the edition is required on purpose
    expect(() => readRoutes(process.cwd())).toThrow(/edition/);
  });
});

/**
 * `patchRoutesOnNavigation` is react-router's one API for adding routes after
 * the tree is built. Every router goes through this module, so keeping the
 * option out of it keeps the built tree complete, and the manifest with it.
 */
it("never patches routes in after the tree is built", () => {
  const createRouter = fs.readFileSync(
    path.join(process.cwd(), "frontend/src/metabase/router/create-router.tsx"),
    "utf8",
  );

  expect(createRouter).not.toContain("patchRoutesOnNavigation");
});
