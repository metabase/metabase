import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupFieldEndpoints,
  setupTableEndpoints,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { UndoListing } from "metabase/common/components/UndoListing";
import { getLastRequestBody } from "metabase/metadata/pages/shared/tests/setup-data-model-backend";
import type { Field, Table } from "metabase-types/api";
import {
  createMockField,
  createMockSegment,
  createMockTable,
} from "metabase-types/api/mocks";

import { TableRequiredFilterSettings } from "./TableRequiredFilterSettings";

const TABLE_ID = 1;
const PUT_ROUTE = `table-${TABLE_ID}-put`;

const CREATED_AT = createMockField({
  id: 11,
  table_id: TABLE_ID,
  display_name: "Created At",
  base_type: "type/DateTime",
  effective_type: "type/DateTime",
});
const UPDATED_AT = createMockField({
  id: 12,
  table_id: TABLE_ID,
  display_name: "Updated At",
  base_type: "type/DateTime",
  effective_type: "type/DateTime",
});
const NAME = createMockField({
  id: 13,
  table_id: TABLE_ID,
  display_name: "Name",
  base_type: "type/Text",
  effective_type: "type/Text",
});
const OPENS_AT = createMockField({
  id: 14,
  table_id: TABLE_ID,
  display_name: "Opens At",
  base_type: "type/Time",
  effective_type: "type/Time",
});
const PASSWORD = createMockField({
  id: 15,
  table_id: TABLE_ID,
  display_name: "Password",
  visibility_type: "sensitive",
});
const LEGACY_ID = createMockField({
  id: 16,
  table_id: TABLE_ID,
  display_name: "Legacy ID",
  visibility_type: "retired",
});
const DELETED_AT = createMockField({
  id: 17,
  table_id: TABLE_ID,
  display_name: "Deleted At",
  base_type: "type/DateTime",
  effective_type: "type/DateTime",
  active: false,
});

const SEGMENTS = [
  createMockSegment({ id: 21, table_id: TABLE_ID, name: "Recent orders" }),
  createMockSegment({ id: 22, table_id: TABLE_ID, name: "Big orders" }),
];

const LAST_30_DAYS = {
  type: "relative-date",
  value: -30,
  unit: "day",
} as const;

type SetupOpts = {
  table?: Partial<Table>;
  inactiveField?: Field;
  layout?: "rows" | "stacked";
  onUpdate?: () => void;
};

function setup({
  table: tableOpts,
  inactiveField,
  layout,
  onUpdate,
}: SetupOpts = {}) {
  const table = createMockTable({
    id: TABLE_ID,
    fields: [CREATED_AT, UPDATED_AT, NAME, OPENS_AT, PASSWORD, LEGACY_ID],
    segments: SEGMENTS,
    ...tableOpts,
  });
  setupTableEndpoints(table);
  if (inactiveField) {
    setupFieldEndpoints(inactiveField);
  }

  renderWithProviders(
    <>
      <TableRequiredFilterSettings
        table={table}
        layout={layout}
        onUpdate={onUpdate}
      />
      <UndoListing />
    </>,
  );
}

function getFieldSelect() {
  return screen.getByRole("combobox", { name: "Required field" });
}

function getSegmentSelect() {
  return screen.getByRole("combobox", { name: "Default segment" });
}

async function getToast(message: string) {
  return within(await screen.findByTestId("undo-list")).findByText(message);
}

async function expectPutBody(body: unknown) {
  await waitFor(() => expect(getLastRequestBody(PUT_ROUTE)).toEqual(body));
}

describe("TableRequiredFilterSettings", () => {
  describe("required field", () => {
    it("offers no required field first, then the fields that can be required", async () => {
      setup();

      await userEvent.click(getFieldSelect());

      const options = (await screen.findAllByRole("option")).map(
        (option) => option.textContent,
      );
      expect(options).toEqual([
        "No required field",
        "Created At",
        "Updated At",
        "Name",
        "Opens At",
      ]);
    });

    it("sets a date field without sending a default", async () => {
      setup({
        table: {
          required_filter_field_id: CREATED_AT.id,
          required_filter_default: LAST_30_DAYS,
        },
      });

      await userEvent.click(getFieldSelect());
      await userEvent.click(
        await screen.findByRole("option", { name: "Updated At" }),
      );

      await expectPutBody({ required_filter_field_id: UPDATED_AT.id });
    });

    it("sets a field that is not a date and clears the default", async () => {
      setup();

      await userEvent.click(getFieldSelect());
      await userEvent.click(
        await screen.findByRole("option", { name: "Name" }),
      );

      await expectPutBody({
        required_filter_field_id: NAME.id,
        required_filter_default: null,
      });
    });

    it("clears the field, with no undo", async () => {
      setup({ table: { required_filter_field_id: CREATED_AT.id } });

      await userEvent.click(getFieldSelect());
      await userEvent.click(
        await screen.findByRole("option", { name: "No required field" }),
      );

      await expectPutBody({ required_filter_field_id: null });
      expect(await getToast("Required field updated")).toBeInTheDocument();
      expect(
        screen.queryByRole("button", { name: "Undo" }),
      ).not.toBeInTheDocument();
    });

    it("shows the message of the server when a save fails", async () => {
      setup();
      fetchMock.modifyRoute(PUT_ROUTE, {
        response: {
          status: 400,
          body: "The required filter field must be active.",
        },
      });

      await userEvent.click(getFieldSelect());
      await userEvent.click(
        await screen.findByRole("option", { name: "Name" }),
      );

      expect(
        await getToast("The required filter field must be active."),
      ).toBeInTheDocument();
    });

    it("says the rule is off when the stored field is sensitive", () => {
      setup({ table: { required_filter_field_id: PASSWORD.id } });

      expect(getFieldSelect()).toHaveValue("");
      expect(getFieldSelect()).toHaveAttribute(
        "placeholder",
        "Password (sensitive)",
      );
      expect(
        screen.getByText("Password is sensitive, so this rule is off"),
      ).toBeInTheDocument();
    });

    it("fetches an inactive stored field and says the rule is off", async () => {
      setup({
        table: {
          required_filter_field_id: DELETED_AT.id,
          required_filter_default: LAST_30_DAYS,
        },
        inactiveField: DELETED_AT,
      });

      expect(
        await screen.findByText("Deleted At is inactive, so this rule is off"),
      ).toBeInTheDocument();
      expect(getFieldSelect()).toHaveAttribute(
        "placeholder",
        "Deleted At (inactive)",
      );
      expect(
        screen.getByRole("button", { name: "Default value" }),
      ).toHaveTextContent("Previous 30 days");
    });
  });

  describe("default value", () => {
    it.each([
      ["a text field", NAME],
      ["a time field", OPENS_AT],
    ])("is not offered for %s", (_, field) => {
      setup({ table: { required_filter_field_id: field.id } });

      expect(
        screen.queryByRole("button", { name: "Default value" }),
      ).not.toBeInTheDocument();
    });

    it("sets a default with undo", async () => {
      setup({ table: { required_filter_field_id: CREATED_AT.id } });

      await userEvent.click(
        screen.getByRole("button", { name: "Default value" }),
      );
      await userEvent.click(
        await screen.findByRole("button", { name: "Apply" }),
      );

      await expectPutBody({ required_filter_default: LAST_30_DAYS });
      expect(await getToast("Default value updated")).toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Undo" }));
      await expectPutBody({ required_filter_default: null });
    });

    it("sets a default that includes the current unit", async () => {
      setup({ table: { required_filter_field_id: CREATED_AT.id } });

      await userEvent.click(
        screen.getByRole("button", { name: "Default value" }),
      );
      await userEvent.click(await screen.findByText("Include today"));
      await userEvent.click(screen.getByRole("button", { name: "Apply" }));

      await expectPutBody({
        required_filter_default: { ...LAST_30_DAYS, include_current: true },
      });
    });

    it("sets a default with an offset", async () => {
      setup({ table: { required_filter_field_id: CREATED_AT.id } });

      await userEvent.click(
        screen.getByRole("button", { name: "Default value" }),
      );
      await userEvent.click(await screen.findByLabelText("Starting from…"));
      await userEvent.click(screen.getByRole("button", { name: "Apply" }));

      await expectPutBody({
        required_filter_default: {
          ...LAST_30_DAYS,
          offset_value: -7,
          offset_unit: "day",
        },
      });
    });

    it("clears the default", async () => {
      setup({
        table: {
          required_filter_field_id: CREATED_AT.id,
          required_filter_default: LAST_30_DAYS,
        },
      });

      await userEvent.click(screen.getByRole("button", { name: "Clear" }));

      await expectPutBody({ required_filter_default: null });
    });
  });

  describe("default segment", () => {
    it("offers no default segment first, then the segments of the table", async () => {
      setup();

      await userEvent.click(getSegmentSelect());

      const options = (await screen.findAllByRole("option")).map(
        (option) => option.textContent,
      );
      expect(options).toEqual([
        "No default segment",
        "Recent orders",
        "Big orders",
      ]);
    });

    it("sets a segment with undo", async () => {
      setup();

      await userEvent.click(getSegmentSelect());
      await userEvent.click(
        await screen.findByRole("option", { name: "Big orders" }),
      );

      await expectPutBody({ default_segment_id: SEGMENTS[1].id });
      expect(await getToast("Default segment updated")).toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Undo" }));
      await expectPutBody({ default_segment_id: null });
    });

    it("tells the page after a save and after an undo, but not after a failed save", async () => {
      const onUpdate = jest.fn<void, []>();
      setup({ onUpdate });

      await userEvent.click(getSegmentSelect());
      await userEvent.click(
        await screen.findByRole("option", { name: "Big orders" }),
      );
      expect(await getToast("Default segment updated")).toBeInTheDocument();
      expect(onUpdate).toHaveBeenCalledTimes(1);

      await userEvent.click(screen.getByRole("button", { name: "Undo" }));
      expect(await getToast("Change undone")).toBeInTheDocument();
      expect(onUpdate).toHaveBeenCalledTimes(2);

      fetchMock.modifyRoute(PUT_ROUTE, {
        response: {
          status: 400,
          body: "The default segment must not be archived.",
        },
      });
      await userEvent.click(getSegmentSelect());
      await userEvent.click(
        await screen.findByRole("option", { name: "Recent orders" }),
      );
      expect(
        await getToast("The default segment must not be archived."),
      ).toBeInTheDocument();
      expect(onUpdate).toHaveBeenCalledTimes(2);
    });

    it("clears the segment", async () => {
      setup({ table: { default_segment_id: SEGMENTS[0].id } });

      await userEvent.click(getSegmentSelect());
      await userEvent.click(
        await screen.findByRole("option", { name: "No default segment" }),
      );

      await expectPutBody({ default_segment_id: null });
    });
  });

  it("describes each input in the stacked layout and labels the default value only for assistive technology", () => {
    setup({
      table: { required_filter_field_id: CREATED_AT.id },
      layout: "stacked",
    });

    expect(
      screen.getByText(
        "New questions on this table must filter on this field. Existing questions are not changed.",
      ),
    ).toBeInTheDocument();
    expect(
      screen.getByText(
        "New questions start with this segment. People can remove it.",
      ),
    ).toBeInTheDocument();
    expect(
      screen.getByRole("button", { name: "Default value" }),
    ).toBeInTheDocument();
    expect(screen.queryByText("Default value")).not.toBeInTheDocument();
  });
});
