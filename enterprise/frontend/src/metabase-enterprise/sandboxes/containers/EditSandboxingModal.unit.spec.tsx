import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupAdhocQueryMetadataEndpoint,
  setupDatabaseMetadataEndpoint,
  setupDatabasesEndpoints,
  setupNativeQuerySnippetEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
  setupUserAttributesEndpoint,
} from "__support__/server-mocks";
import { createMockLocation } from "__support__/state/location";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
  within,
} from "__support__/ui";
import type { ModalComponentProps } from "metabase/common/components/ModalRoute";
import { PLUGIN_REDUCERS, reinitialize } from "metabase/plugins";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import {
  createMockCardQueryMetadata,
  createMockGroup,
  createMockGroupTableAccessPolicy,
} from "metabase-types/api/mocks";
import {
  PEOPLE,
  PEOPLE_ID,
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import sandboxingReducer from "../actions";
import { getGroupTableAccessPolicy } from "../selectors";

import EditSandboxingModal from "./EditSandboxingModal";

const GROUP_ID = 1;

const POLICY = createMockGroupTableAccessPolicy({
  id: 1,
  table_id: PEOPLE_ID,
  group_id: GROUP_ID,
  dataset_query: Lib.toJsQuery(
    Lib.createTestQuery(SAMPLE_PROVIDER, {
      stages: [{ source: { type: "table", id: PEOPLE_ID } }],
    }),
  ),
  conversion_state: "closed",
  permission_id: 50,
  attribute_remappings: {
    foo: ["dimension", ["field", PEOPLE.EMAIL, null], { "stage-number": 0 }],
  },
});

const setup = async () => {
  mockGetBoundingClientRect();
  const database = createSampleDatabase();
  setupDatabasesEndpoints([database]);
  setupDatabaseMetadataEndpoint(database);
  setupAdhocQueryMetadataEndpoint(
    createMockCardQueryMetadata({ databases: [database] }),
  );
  setupRecentViewsAndSelectionsEndpoints([]);
  setupNativeQuerySnippetEndpoints();
  setupUserAttributesEndpoint(["foo", "bar"]);
  fetchMock.get("path:/api/mt/gtap", POLICY);
  fetchMock.post("path:/api/mt/gtap/validate", 204);
  fetchMock.get(
    `path:/api/permissions/group/${GROUP_ID}`,
    createMockGroup({ id: GROUP_ID, name: "Sales", members: [] }),
  );

  const onClose = jest.fn<void, []>();
  const props: ModalComponentProps = {
    params: {
      databaseId: String(SAMPLE_DB_ID),
      tableId: String(PEOPLE_ID),
      groupId: String(GROUP_ID),
    },
    location: createMockLocation({
      pathname: `/admin/permissions/data/database/${SAMPLE_DB_ID}/table/${PEOPLE_ID}/segmented/group/${GROUP_ID}`,
    }),
    onClose,
  };

  const { store } = renderWithProviders(<EditSandboxingModal {...props} />);
  await waitForLoaderToBeRemoved();

  const getDraft = () =>
    getGroupTableAccessPolicy(store.getState(), {
      params: { groupId: GROUP_ID, tableId: PEOPLE_ID },
    });

  return { onClose, getDraft };
};

const editQuery = async () => {
  await userEvent.click(
    await screen.findByRole("button", { name: /Edit query/ }),
  );
  return await screen.findByRole("dialog", { name: "Sandbox query" });
};

describe("EditSandboxingModal container", () => {
  beforeAll(() => {
    PLUGIN_REDUCERS.sandboxingPlugin = sandboxingReducer;
  });

  afterAll(() => {
    reinitialize();
  });

  it("should hide the sandbox modal behind the query editor, and show it again on Cancel", async () => {
    const { onClose, getDraft } = await setup();

    const editor = await editQuery();
    expect(
      screen.getByText("Configure row and column security for this table"),
    ).not.toBeVisible();

    await userEvent.click(
      within(editor).getByRole("button", { name: "Cancel" }),
    );

    await waitFor(() =>
      expect(
        screen.queryByRole("dialog", { name: "Sandbox query" }),
      ).not.toBeInTheDocument(),
    );
    expect(
      screen.getByText("Configure row and column security for this table"),
    ).toBeVisible();
    expect(screen.getByTestId("sandbox-query-notebook")).toBeInTheDocument();
    expect(onClose).not.toHaveBeenCalled();
    expect(getDraft()).toBeUndefined();
  });

  it("should stage the edited sandbox in the grid and close on Done", async () => {
    const { onClose, getDraft } = await setup();

    const editor = await editQuery();
    await userEvent.click(within(editor).getByLabelText("Remove mapping"));
    await userEvent.click(within(editor).getByRole("button", { name: "Done" }));

    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
    expect(getDraft()).toEqual({
      id: POLICY.id,
      group_id: GROUP_ID,
      table_id: PEOPLE_ID,
      attribute_remappings: {},
    });
  });
});
