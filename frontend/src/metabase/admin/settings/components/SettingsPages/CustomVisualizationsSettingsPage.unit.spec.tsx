import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterprisePlugins } from "__support__/enterprise";
import {
  setupPropertiesEndpoints,
  setupSettingsEndpoints,
  setupTokenStatusEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { api } from "metabase/api/client";
import { Route } from "metabase/router";
import type { CustomVizPlugin } from "metabase-types/api";
import {
  createMockCustomVizPlugin,
  createMockSettingDefinition,
  createMockSettings,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import {
  CustomVisualizationsFormPage,
  CustomVisualizationsManagePage,
} from "./CustomVisualizationsSettingsPage";

const LIST_PATH = "/admin/settings/custom-visualizations";

const DEMO_VIZ = createMockCustomVizPlugin({
  id: 4,
  identifier: "demo-viz",
  display_name: "demo-viz",
  bundle_hash: "a1b2c3d4e5f60718293a4b5c6d7e8f90",
  metabase_version: ">=1.59.0",
});

const DEMO_VIZ_2 = createMockCustomVizPlugin({
  id: 7,
  identifier: "demo-viz-2",
  display_name: "demo-viz-2",
  icon: "icon-2.svg",
  bundle_hash: "ffeeddccbbaa99887766554433221100",
  metabase_version: ">=1.60.0",
});

const INVALID_ARCHIVE_MESSAGE =
  "Bundle is not a valid tar.gz archive: Not in GZIP format";
const IDENTIFIER_MISMATCH_MESSAGE =
  'Bundle manifest "name" (demo-viz) does not match the plugin\'s identifier (demo-viz-2).';

function createBundleFile(name: string) {
  return new File(["not a tarball"], name, { type: "application/gzip" });
}

async function setup({
  initialRoute,
  plugins = [DEMO_VIZ, DEMO_VIZ_2],
}: {
  initialRoute: string;
  plugins?: CustomVizPlugin[];
}) {
  const instanceSettings = {
    "custom-viz-enabled": true,
    "csp-img-enabled": true,
    "token-features": createMockTokenFeatures({
      "custom-viz": true,
      "custom-viz-available": true,
    }),
  };
  const settings = mockSettings(instanceSettings);
  setupEnterprisePlugins();

  setupPropertiesEndpoints(createMockSettings(instanceSettings));
  setupSettingsEndpoints([
    createMockSettingDefinition({ key: "custom-viz-enabled", value: true }),
    createMockSettingDefinition({ key: "csp-img-enabled", value: true }),
  ]);
  setupTokenStatusEndpoint({ valid: true });
  fetchMock.get("path:/api/ee/custom-viz-plugin", plugins);

  const { router } = renderWithProviders(
    <Route path={LIST_PATH}>
      <Route index element={<CustomVisualizationsManagePage />} />
      <Route path="new" element={<CustomVisualizationsFormPage />} />
      <Route path="edit/:id" element={<CustomVisualizationsFormPage />} />
    </Route>,
    {
      withRouter: true,
      initialRoute,
      storeInitialState: createMockState({ settings }),
    },
  );

  return { router: router! };
}

function getBundleInput() {
  const form = screen.getByTestId("custom-viz-settings-form");
  // eslint-disable-next-line testing-library/no-node-access -- the dropzone input has no role or label
  const input = form.querySelector('input[type="file"]');
  if (!(input instanceof HTMLInputElement)) {
    throw new Error("Bundle input not found");
  }
  return input;
}

/**
 * jsdom serializes a multipart body to "[object FormData]" once it reaches
 * fetch, so read the body one step earlier: spy on the API client without
 * replacing it, and return the file of each request with this method and URL.
 * A request without a FormData body, or without a file, shows up as null.
 */
function recordUploads() {
  const request = jest.spyOn(api, "request");
  return (method: "POST" | "PUT", url: string) =>
    request.mock.calls
      .map(([options]) => options)
      .filter((options) => options.method === method && options.url === url)
      .map(({ body }) => {
        const file = body instanceof FormData ? body.get("file") : null;
        return file instanceof File ? file.name : null;
      });
}

function countUploads(method: "POST" | "PUT", path: string) {
  return fetchMock.callHistory
    .calls()
    .filter(
      (call) =>
        call.request?.method === method && new URL(call.url).pathname === path,
    ).length;
}

describe("custom visualizations settings pages", () => {
  afterEach(() => {
    jest.restoreAllMocks();
  });

  describe("add form", () => {
    it("keeps submit disabled until a bundle is selected, then shows the server's rejection inline and stays on the form", async () => {
      fetchMock.post("path:/api/ee/custom-viz-plugin", {
        status: 400,
        body: { message: INVALID_ARCHIVE_MESSAGE },
      });
      const getUploadedFiles = recordUploads();
      const { router } = await setup({ initialRoute: `${LIST_PATH}/new` });

      const submit = await screen.findByRole("button", {
        name: "Add visualization",
      });
      expect(submit).toBeDisabled();

      await userEvent.upload(getBundleInput(), createBundleFile("broken.tgz"));
      expect(await screen.findByText("broken.tgz")).toBeInTheDocument();
      expect(submit).toBeEnabled();

      await userEvent.click(submit);

      const form = screen.getByTestId("custom-viz-settings-form");
      expect(
        await within(form).findByText(/Bundle is not a valid tar\.gz archive/),
      ).toBeInTheDocument();
      expect(countUploads("POST", "/api/ee/custom-viz-plugin")).toBe(1);
      expect(getUploadedFiles("POST", "/api/ee/custom-viz-plugin")).toEqual([
        "broken.tgz",
      ]);
      expect(router.location.pathname).toBe(`${LIST_PATH}/new`);
    });
  });

  describe("edit form", () => {
    it("shows the server's rejection of a bundle for another plugin inline and stays on the edit form", async () => {
      fetchMock.put(`path:/api/ee/custom-viz-plugin/${DEMO_VIZ_2.id}/bundle`, {
        status: 400,
        body: { message: IDENTIFIER_MISMATCH_MESSAGE },
      });
      const getUploadedFiles = recordUploads();
      const { router } = await setup({
        initialRoute: `${LIST_PATH}/edit/${DEMO_VIZ_2.id}`,
      });

      expect(
        await screen.findByRole("heading", {
          name: "Replace bundle for demo-viz-2",
        }),
      ).toBeInTheDocument();

      await userEvent.upload(
        getBundleInput(),
        createBundleFile("demo-viz.tgz"),
      );
      await userEvent.click(screen.getByRole("button", { name: /Replace$/ }));

      const form = screen.getByTestId("custom-viz-settings-form");
      expect(
        await within(form).findByText(/does not match the plugin's identifier/),
      ).toBeInTheDocument();
      expect(
        countUploads(
          "PUT",
          `/api/ee/custom-viz-plugin/${DEMO_VIZ_2.id}/bundle`,
        ),
      ).toBe(1);
      expect(
        getUploadedFiles(
          "PUT",
          `/api/ee/custom-viz-plugin/${DEMO_VIZ_2.id}/bundle`,
        ),
      ).toEqual(["demo-viz.tgz"]);
      expect(router.location.pathname).toBe(
        `${LIST_PATH}/edit/${DEMO_VIZ_2.id}`,
      );
    });
  });

  describe("list", () => {
    it("shows every plugin with its icon, bundle hash and required Metabase version", async () => {
      await setup({ initialRoute: LIST_PATH });

      expect(await screen.findByText("demo-viz-2")).toBeInTheDocument();
      expect(screen.getByText("demo-viz")).toBeInTheDocument();

      expect(screen.getByRole("img", { name: "demo-viz" })).toHaveStyle(
        `mask-image: url(/api/ee/custom-viz-plugin/${DEMO_VIZ.id}/asset?path=icon.svg)`,
      );
      expect(screen.getByRole("img", { name: "demo-viz-2" })).toHaveStyle(
        `mask-image: url(/api/ee/custom-viz-plugin/${DEMO_VIZ_2.id}/asset?path=icon-2.svg)`,
      );

      expect(screen.getByText("Bundle: a1b2c3d4")).toBeInTheDocument();
      expect(screen.getByText("Bundle: ffeeddcc")).toBeInTheDocument();
      expect(
        screen.getByText("Requires Metabase >=1.59.0"),
      ).toBeInTheDocument();
      expect(
        screen.getByText("Requires Metabase >=1.60.0"),
      ).toBeInTheDocument();
      expect(screen.getAllByText(/^Requires Metabase /)).toHaveLength(2);
    });

    it("opens an empty add form from the Add button", async () => {
      const { router } = await setup({ initialRoute: LIST_PATH });

      await userEvent.click(await screen.findByRole("link", { name: /Add$/ }));

      expect(
        await screen.findByRole("heading", { name: "Add a new visualization" }),
      ).toBeInTheDocument();
      expect(router.location.pathname).toBe(`${LIST_PATH}/new`);
      expect(
        screen.getByRole("button", { name: "Add visualization" }),
      ).toBeDisabled();
    });

    it("opens the edit form only from the row's Plugin actions menu, not from the row itself", async () => {
      const { router } = await setup({ initialRoute: LIST_PATH });

      await userEvent.click(await screen.findByText("demo-viz-2"));
      expect(router.location.pathname).toBe(LIST_PATH);
      expect(
        screen.queryByRole("heading", { name: /Replace bundle for/ }),
      ).not.toBeInTheDocument();

      const [, secondRowActions] = screen.getAllByRole("button", {
        name: "Plugin actions",
      });
      await userEvent.click(secondRowActions);
      await userEvent.click(
        await screen.findByRole("menuitem", { name: /Replace bundle/ }),
      );

      expect(
        await screen.findByRole("heading", {
          name: "Replace bundle for demo-viz-2",
        }),
      ).toBeInTheDocument();
      await waitFor(() =>
        expect(router.location.pathname).toBe(
          `${LIST_PATH}/edit/${DEMO_VIZ_2.id}`,
        ),
      );
    });
  });
});
