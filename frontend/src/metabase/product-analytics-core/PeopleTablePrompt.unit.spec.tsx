import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import type { Field, Table } from "metabase-types/api";
import {
  createMockField,
  createMockTable,
  createMockUser,
} from "metabase-types/api/mocks";

import { PeopleTablePrompt } from "./PeopleTablePrompt";

const EVENTS_ID = 1;
const PEOPLE_ID = 2;
const DATABASE_ID = 3;

const ANONYMOUS_ID = createMockField({
  id: 11,
  table_id: EVENTS_ID,
  name: "anonymous_id",
});

const USER_ID = createMockField({
  id: 12,
  table_id: EVENTS_ID,
  name: "user_id",
});

const linkField = (field: Field, targetTableId: number): Field => ({
  ...field,
  semantic_type: "type/FK",
  target: createMockField({ table_id: targetTableId, name: "id" }),
});

type SetupOpts = {
  entityType?: Table["entity_type"];
  fields?: Field[];
  personColumnName?: string | null;
  canWriteTable?: boolean;
  isAdmin?: boolean;
};

const setup = ({
  entityType = "entity/EventTable",
  fields = [ANONYMOUS_ID, USER_ID],
  personColumnName = USER_ID.name,
  canWriteTable = true,
  isAdmin = true,
}: SetupOpts = {}) => {
  const table = createMockTable({
    id: EVENTS_ID,
    db_id: DATABASE_ID,
    schema: "analytics",
    can_write: canWriteTable,
    entity_type: entityType,
    fields,
  });
  renderWithProviders(
    <PeopleTablePrompt
      table={table}
      personColumnName={personColumnName}
      setUpMessage="Link a people table to see their properties."
      askAdminMessage="Ask an admin to link a people table."
    />,
    {
      storeInitialState: createMockState({
        currentUser: createMockUser({ is_superuser: isAdmin }),
      }),
    },
  );
};

describe("PeopleTablePrompt", () => {
  it("links to the person column's field while no people table is linked", () => {
    setup();

    expect(
      screen.getByText(/Link a people table to see their properties/),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: "Set up a foreign key" }),
    ).toHaveAttribute(
      "href",
      `/data-studio/data/database/${DATABASE_ID}/schema/${DATABASE_ID}:analytics/table/${EVENTS_ID}/field/${USER_ID.id}`,
    );
  });

  it("asks someone who can't edit the table to ask an admin", () => {
    setup({ canWriteTable: false });

    expect(
      screen.getByText("Ask an admin to link a people table."),
    ).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  it("asks someone without Data Studio access to ask an admin", () => {
    setup({ isAdmin: false });

    expect(
      screen.getByText("Ask an admin to link a people table."),
    ).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  it("says nothing once the person column links to a people table", () => {
    setup({ fields: [ANONYMOUS_ID, linkField(USER_ID, PEOPLE_ID)] });

    expect(screen.queryByText(/people table/)).not.toBeInTheDocument();
  });

  it("still asks when only another column links to a people table", () => {
    setup({ fields: [linkField(ANONYMOUS_ID, PEOPLE_ID), USER_ID] });

    expect(
      screen.getByText(/Link a people table to see their properties/),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: "Set up a foreign key" }),
    ).toHaveAttribute(
      "href",
      `/data-studio/data/database/${DATABASE_ID}/schema/${DATABASE_ID}:analytics/table/${EVENTS_ID}/field/${USER_ID.id}`,
    );
  });

  it("still asks when the person column links back to the event table", () => {
    setup({ fields: [ANONYMOUS_ID, linkField(USER_ID, EVENTS_ID)] });

    expect(
      screen.getByText(/Link a people table to see their properties/),
    ).toBeInTheDocument();
  });

  it("says nothing without a person column", () => {
    setup({ personColumnName: null });

    expect(screen.queryByText(/people table/)).not.toBeInTheDocument();
  });

  it("says nothing when the table doesn't have the person column", () => {
    setup({ personColumnName: "deleted_id" });

    expect(screen.queryByText(/people table/)).not.toBeInTheDocument();
  });

  it("says nothing on a table that isn't an event table", () => {
    setup({ entityType: "entity/GenericTable" });

    expect(screen.queryByText(/people table/)).not.toBeInTheDocument();
  });
});
