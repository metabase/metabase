import { renderWithProviders, screen } from "__support__/ui";
import { createMockField, createMockTable } from "metabase-types/api/mocks";

import type { DrillBuild } from "../use-analysis";

import { DrillModal } from "./DrillModal";

const EVENTS_ID = 1;

const EVENT_TABLE = createMockTable({
  id: EVENTS_ID,
  entity_type: "entity/EventTable",
  fields: [createMockField({ id: 2, table_id: EVENTS_ID, name: "user_id" })],
  event_settings: { "columns.person": "user_id" },
});

type SetupOpts = {
  drill: DrillBuild;
};

const setup = ({ drill }: SetupOpts) => {
  renderWithProviders(
    <DrillModal
      title="People active on 6 days"
      table={EVENT_TABLE}
      drill={drill}
      onClose={jest.fn()}
    />,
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

  it("asks for a people table while the person column links to none", () => {
    setup({ drill: { error: null } });

    expect(
      screen.getByText(
        "Ask an admin to link a people table to see people's properties here.",
      ),
    ).toBeInTheDocument();
  });
});
