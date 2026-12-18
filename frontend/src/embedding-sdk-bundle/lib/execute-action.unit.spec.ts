import fetchMock from "fetch-mock";

import type { SdkStore } from "embedding-sdk-bundle/store/types";
import {
  type ActionStoreOpts,
  REQUEST_DISCOUNT,
  REQUEST_DISCOUNT_ACTION,
  REQUEST_DISCOUNT_FILE,
  REQUEST_DISCOUNT_FILE_PATH,
  RUN_PATH,
  createActionStore,
} from "embedding-sdk-bundle/test/mocks/http-action";
import { DATA_APP_DEV_RESOURCE_PATH } from "embedding-sdk-shared/constants/data-app-dev-resource";
import { Api } from "metabase/api";
import { EMBEDDING_SDK_CONFIG } from "metabase/embedding-sdk/config";
import { createMockUser } from "metabase-types/api/mocks";

import { executeAction } from "./execute-action";

const NUMERIC_ID = 42;
const ENTITY_ID = "abc123def456abc123def";

let activeStore: SdkStore | undefined;

function setup(opts?: ActionStoreOpts) {
  activeStore = createActionStore(opts);
  return activeStore;
}

describe("executeAction", () => {
  afterEach(() => {
    activeStore?.dispatch(Api.util.resetApiState());
    activeStore = undefined;
    fetchMock.removeRoutes().clearHistory();
    EMBEDDING_SDK_CONFIG.isDataApp = false;
    EMBEDDING_SDK_CONFIG.isDataAppDev = false;
    jest.restoreAllMocks();
  });

  describe("an action definition", () => {
    const ACTION_ENTITY_ID = "appActionEntity000091";
    const ACTION_ID = 91;
    const definition = {
      entityId: ACTION_ENTITY_ID,
      kind: "row/update" as const,
      parameters: { id: { jsType: "number", required: true } },
    };
    const tableDefinition = {
      entityId: ACTION_ENTITY_ID,
      kind: "row/update" as const,
      table: { id: 3 },
    };
    const ACTION_FILE = `path:${DATA_APP_DEV_RESOURCE_PATH}/${ACTION_ENTITY_ID}`;
    const mockActionFile = (settings = {}) => {
      fetchMock.get(ACTION_FILE, {
        body: {
          implicit: [
            { kind: "row/update", table_id: ["Warehouse", "public", "teams"] },
          ],
          ...settings,
        },
      });
      fetchMock.post("path:/api/dataset/instance", {
        query: { database: 2, stages: [{ "source-table": 7 }] },
      });
    };

    it.each([
      { name: "a definition", actionId: definition },
      { name: "an older app's table definition", actionId: tableDefinition },
    ])(
      "runs the saved action of $name by its entityId in a published app",
      async ({ actionId }) => {
        EMBEDDING_SDK_CONFIG.isDataApp = true;
        fetchMock.post("path:/api/eid-translation/translate", {
          entity_ids: {
            [ACTION_ENTITY_ID]: { id: ACTION_ID, type: "action", status: "ok" },
          },
        });
        fetchMock.post(`path:/api/action/${ACTION_ID}/execute`, {
          status: 200,
          body: { "rows-updated": [1] },
        });

        const result = await executeAction(setup())({
          actionId,
          parameters: { id: 1 },
        });

        expect(result).toEqual({ "rows-updated": [1] });
        const calls = fetchMock.callHistory.calls(
          `path:/api/action/${ACTION_ID}/execute`,
        );
        expect(calls).toHaveLength(1);
        expect(JSON.parse(String(calls[0].options.body))).toEqual({
          parameters: { id: 1 },
        });
      },
    );

    it("runs the action of a definition's file in the repository, without saving it, in the dev preview", async () => {
      EMBEDDING_SDK_CONFIG.isDataApp = true;
      EMBEDDING_SDK_CONFIG.isDataAppDev = true;
      mockActionFile();
      fetchMock.post("path:/api/action/execute", {
        status: 200,
        body: { "rows-updated": [1] },
      });

      await executeAction(setup())({
        actionId: definition,
        parameters: { id: 1 },
      });

      const calls = fetchMock.callHistory.calls("path:/api/action/execute");
      expect(calls).toHaveLength(1);
      expect(JSON.parse(String(calls[0].options.body))).toEqual({
        action: {
          name: "row/update",
          type: "implicit",
          kind: "row/update",
          table_id: 7,
        },
        parameters: { id: 1 },
      });
      expect(
        fetchMock.callHistory.calls("path:/api/eid-translation/translate"),
      ).toHaveLength(0);
    });

    it("sends the form settings of a definition's file in the dev preview, so it hides and defaults fields as the published app does", async () => {
      EMBEDDING_SDK_CONFIG.isDataApp = true;
      EMBEDDING_SDK_CONFIG.isDataAppDev = true;
      const visualizationSettings = {
        fields: {
          name: { id: "name", hidden: true },
          status: { id: "status", defaultValue: "active" },
        },
      };
      mockActionFile({ visualization_settings: visualizationSettings });
      fetchMock.post("path:/api/action/execute", {
        status: 200,
        body: { "rows-updated": [1] },
      });

      await executeAction(setup())({
        actionId: definition,
        parameters: { id: 1 },
      });

      const calls = fetchMock.callHistory.calls("path:/api/action/execute");
      expect(calls).toHaveLength(1);
      expect(JSON.parse(String(calls[0].options.body))).toEqual({
        action: {
          name: "row/update",
          type: "implicit",
          kind: "row/update",
          table_id: 7,
          visualization_settings: visualizationSettings,
        },
        parameters: { id: 1 },
      });
    });

    it("throws the dev server's error when the repository has no file for the entity ID", async () => {
      EMBEDDING_SDK_CONFIG.isDataApp = true;
      EMBEDDING_SDK_CONFIG.isDataAppDev = true;
      fetchMock.get(ACTION_FILE, {
        status: 404,
        body: "No YAML file has the entity_id.",
      });

      await expect(
        executeAction(setup())({ actionId: definition, parameters: { id: 1 } }),
      ).rejects.toThrow("No YAML file has the entity_id.");
    });

    it("runs an older app's table definition on its table, without saving it, in the dev preview", async () => {
      EMBEDDING_SDK_CONFIG.isDataApp = true;
      EMBEDDING_SDK_CONFIG.isDataAppDev = true;
      fetchMock.post("path:/api/action/execute", {
        status: 200,
        body: { "rows-updated": [1] },
      });

      await executeAction(setup())({
        actionId: tableDefinition,
        parameters: { id: 1 },
      });

      const calls = fetchMock.callHistory.calls("path:/api/action/execute");
      expect(calls).toHaveLength(1);
      expect(JSON.parse(String(calls[0].options.body))).toEqual({
        action: {
          name: "row/update",
          type: "implicit",
          kind: "row/update",
          table_id: 3,
        },
        parameters: { id: 1 },
      });
      expect(
        fetchMock.callHistory.calls("path:/api/eid-translation/translate"),
      ).toHaveLength(0);
    });

    it("runs the saved action an older app's definition names by `action.id`", async () => {
      EMBEDDING_SDK_CONFIG.isDataApp = true;
      fetchMock.post("path:/api/eid-translation/translate", {
        entity_ids: {
          [ACTION_ENTITY_ID]: { id: ACTION_ID, type: "action", status: "ok" },
        },
      });
      fetchMock.post(`path:/api/action/${ACTION_ID}/execute`, {
        status: 200,
        body: { "rows-updated": [1] },
      });

      const result = await executeAction(setup())({
        actionId: { action: { id: ACTION_ENTITY_ID } },
        parameters: { id: 1 },
      });

      expect(result).toEqual({ "rows-updated": [1] });
      expect(
        fetchMock.callHistory.calls(`path:/api/action/${ACTION_ID}/execute`),
      ).toHaveLength(1);
    });

    it("refuses a raw id inside a data app", async () => {
      EMBEDDING_SDK_CONFIG.isDataApp = true;

      await expect(
        executeAction(setup())({ actionId: NUMERIC_ID }),
      ).rejects.toThrow("passed to `useAction` as a raw id");
    });
  });

  describe("an HTTP action definition", () => {
    const GET_DEAL = { ...REQUEST_DISCOUNT, entityId: "getDeal00000000000001" };
    const HTTP_EXECUTE_PATH = `path:/api/action/${REQUEST_DISCOUNT.entityId}/execute`;
    const REQUEST_ID = "1b9d6bcd-bbfd-4b2d-9b5d-ab8dfbbd4bed";

    it("runs the action its entity_id names, with the request id, in a data app", async () => {
      EMBEDDING_SDK_CONFIG.isDataApp = true;
      fetchMock.post(HTTP_EXECUTE_PATH, {
        status: 200,
        body: { status: "granted" },
      });

      const result = await executeAction(setup())({
        actionId: REQUEST_DISCOUNT,
        parameters: { deal_id: 1 },
        requestId: REQUEST_ID,
      });

      expect(result).toEqual({ status: "granted" });
      const calls = fetchMock.callHistory.calls(HTTP_EXECUTE_PATH);
      expect(calls).toHaveLength(1);
      expect(JSON.parse(String(calls[0].options.body))).toEqual({
        parameters: { deal_id: 1 },
      });
      expect(calls[0].options.headers).toHaveProperty(
        "x-metabase-request-id",
        REQUEST_ID,
      );
      expect(
        fetchMock.callHistory.calls("path:/api/eid-translation/translate"),
      ).toHaveLength(0);
      expect(
        fetchMock.callHistory.calls("path:/api/action/execute"),
      ).toHaveLength(0);
    });

    it("runs the action from its file in the app's repository for an admin in the dev preview", async () => {
      EMBEDDING_SDK_CONFIG.isDataApp = true;
      EMBEDDING_SDK_CONFIG.isDataAppDev = true;
      fetchMock.get(REQUEST_DISCOUNT_FILE_PATH, REQUEST_DISCOUNT_FILE);
      fetchMock.post(RUN_PATH, { status: 200, body: { status: "pending" } });

      const result = await executeAction(setup({ isAdmin: true }))({
        actionId: REQUEST_DISCOUNT,
        parameters: { deal_id: 1 },
        requestId: REQUEST_ID,
      });

      expect(result).toEqual({ status: "pending" });
      const calls = fetchMock.callHistory.calls(RUN_PATH);
      expect(calls).toHaveLength(1);
      expect(JSON.parse(String(calls[0].options.body))).toEqual({
        action: REQUEST_DISCOUNT_ACTION,
        parameters: { deal_id: 1 },
      });
      expect(fetchMock.callHistory.calls(HTTP_EXECUTE_PATH)).toHaveLength(0);
    });

    it("waits for the user in the dev preview, so that a call made before the user loads runs for an admin", async () => {
      EMBEDDING_SDK_CONFIG.isDataApp = true;
      EMBEDDING_SDK_CONFIG.isDataAppDev = true;
      fetchMock.get(
        "path:/api/user/current",
        createMockUser({ is_superuser: true }),
      );
      fetchMock.get(REQUEST_DISCOUNT_FILE_PATH, REQUEST_DISCOUNT_FILE);
      fetchMock.post(RUN_PATH, { status: 200, body: { status: "pending" } });

      const result = await executeAction(setup({ hasUser: false }))({
        actionId: REQUEST_DISCOUNT,
        parameters: { deal_id: 1 },
      });

      expect(result).toEqual({ status: "pending" });
      expect(fetchMock.callHistory.calls(RUN_PATH)).toHaveLength(1);
    });

    it("runs nothing for a user who isn't an admin in the dev preview, and says so once", async () => {
      EMBEDDING_SDK_CONFIG.isDataApp = true;
      EMBEDDING_SDK_CONFIG.isDataAppDev = true;
      const consoleError = jest
        .spyOn(console, "error")
        .mockImplementation(() => undefined);
      const store = setup({ isAdmin: false });

      const results = [
        await executeAction(store)({
          actionId: REQUEST_DISCOUNT,
          parameters: { deal_id: 1 },
        }),
        await executeAction(store)({
          actionId: GET_DEAL,
          parameters: { deal_id: 1 },
        }),
      ];

      expect(results).toEqual([{}, {}]);
      expect(fetchMock.callHistory.calls()).toHaveLength(0);
      expect(consoleError).toHaveBeenCalledTimes(1);
      expect(consoleError).toHaveBeenCalledWith(
        "HTTP actions don't run in the preview of a user who isn't an admin: they return no result here and run once the app is imported.",
      );
    });
  });

  it("sends no request id for an action that isn't an HTTP action", async () => {
    fetchMock.post(`path:/api/action/${NUMERIC_ID}/execute`, {
      status: 200,
      body: { "rows-affected": 7 },
    });

    await executeAction(setup())({
      actionId: NUMERIC_ID,
      parameters: { id: 1 },
      requestId: "1b9d6bcd-bbfd-4b2d-9b5d-ab8dfbbd4bed",
    });

    const calls = fetchMock.callHistory.calls(
      `path:/api/action/${NUMERIC_ID}/execute`,
    );
    expect(calls).toHaveLength(1);
    expect(calls[0].options.headers).not.toHaveProperty(
      "x-metabase-request-id",
    );
  });

  it("POSTs to /api/action/:id/execute with the given parameters", async () => {
    fetchMock.post(`path:/api/action/${NUMERIC_ID}/execute`, {
      status: 200,
      body: { "rows-affected": 7 },
    });

    const result = await executeAction(setup())({
      actionId: NUMERIC_ID,
      parameters: { id: 1, name: "European" },
    });

    expect(result).toEqual({ "rows-affected": 7 });
    const calls = fetchMock.callHistory.calls(
      `path:/api/action/${NUMERIC_ID}/execute`,
    );
    expect(calls).toHaveLength(1);
    const body = JSON.parse(String(calls[0].options.body));
    expect(body).toEqual({ parameters: { id: 1, name: "European" } });
  });

  it("defaults `parameters` to `{}` when omitted", async () => {
    fetchMock.post(`path:/api/action/${NUMERIC_ID}/execute`, {
      status: 200,
      body: { "rows-affected": 0 },
    });

    await executeAction(setup())({ actionId: NUMERIC_ID });

    const calls = fetchMock.callHistory.calls(
      `path:/api/action/${NUMERIC_ID}/execute`,
    );
    expect(calls).toHaveLength(1);
    expect(JSON.parse(String(calls[0].options.body))).toEqual({
      parameters: {},
    });
  });

  it("routes the request to /api/action/:eid/execute when given an entity_id string", async () => {
    fetchMock.post(`path:/api/action/${ENTITY_ID}/execute`, {
      status: 200,
      body: { "created-row": { id: 1 } },
    });

    const result = await executeAction(setup())({
      actionId: ENTITY_ID,
      parameters: { name: "Jane" },
    });

    expect(result).toEqual({ "created-row": { id: 1 } });
    expect(
      fetchMock.callHistory.calls(`path:/api/action/${ENTITY_ID}/execute`),
    ).toHaveLength(1);
    // and not to the numeric-id path
    expect(
      fetchMock.callHistory.calls(`path:/api/action/${NUMERIC_ID}/execute`),
    ).toHaveLength(0);
  });

  it("rejects with the client error shape on a non-2xx response", async () => {
    fetchMock.post(`path:/api/action/${NUMERIC_ID}/execute`, {
      status: 403,
      body: { message: "denied" },
    });

    await expect(
      executeAction(setup())({
        actionId: NUMERIC_ID,
        parameters: { id: 1 },
      }),
    ).rejects.toMatchObject({
      status: 403,
      data: { message: "denied" },
    });
  });
});
