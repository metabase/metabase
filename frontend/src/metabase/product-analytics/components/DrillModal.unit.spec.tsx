import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import {
  createMockField,
  createMockTable,
  createMockUser,
} from "metabase-types/api/mocks";

import type { DrillBuild } from "../use-analysis";

import { DrillModal } from "./DrillModal";

const EVENTS_ID = 1;

const EVENT_TABLE = createMockTable({
  id: EVENTS_ID,
  entity_type: "entity/EventTable",
  can_write: true,
  fields: [createMockField({ id: 2, table_id: EVENTS_ID, name: "user_id" })],
});

type SetupOpts = {
  drill: DrillBuild;
  isAdmin?: boolean;
};

const setup = ({ drill, isAdmin = false }: SetupOpts) => {
  renderWithProviders(
    <DrillModal
      title="People active on 6 days"
      table={EVENT_TABLE}
      personColumnName="user_id"
      drill={drill}
      vizSettings={{}}
      onClose={jest.fn()}
    />,
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
      }),
    },
  );
};

describe("DrillModal", () => {
  it("shows why the drill's query couldn't be built", () => {
    setup({ drill: { error: new Error("The planner can't drill here") } });

    expect(
      screen.getByRole("dialog", { name: "People active on 6 days" }),
    ).toBeInTheDocument();
    expect(
      screen.getByText("The planner can't drill here"),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("button", { name: "Open as a SQL question" }),
    ).not.toBeInTheDocument();
  });

  it("falls back to a generic message for an error without one", () => {
    setup({ drill: { error: null } });

    expect(screen.getByText("Something went wrong")).toBeInTheDocument();
  });

  it("links someone who can edit the table to set up a people table", () => {
    setup({ drill: { error: null }, isAdmin: true });

    expect(
      screen.getByText(/Link a people table to see their properties here/),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: "Set up a foreign key" }),
    ).toBeInTheDocument();
  });

  it("asks anyone else to ask an admin for a people table", () => {
    setup({ drill: { error: null } });

    expect(
      screen.getByText(
        "Ask an admin to link a people table to see people's properties here.",
      ),
    ).toBeInTheDocument();
  });
});
