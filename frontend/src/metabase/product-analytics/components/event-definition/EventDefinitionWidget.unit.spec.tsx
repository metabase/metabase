import userEvent from "@testing-library/user-event";

import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { renderWithProviders, screen } from "__support__/ui";
import { selectMetadataProvider } from "metabase/metadata-store";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type { AnalysisEvent } from "metabase-lib/analysis";
import type { TestFilterSpec } from "metabase-types/api";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { getQueryEventDefinition } from "../../event-definition";
import { getTableQuery } from "../../test-utils";

import { EventDefinitionWidget } from "./EventDefinitionWidget";

const DATABASE = createSampleDatabase();

const STATE = createMockState({
  entities: createMockEntitiesState({ databases: [DATABASE] }),
});

const PROVIDER = selectMetadataProvider(STATE, DATABASE.id);

const TOTAL_ABOVE_100: TestFilterSpec = {
  type: "operator",
  operator: ">",
  args: [
    { type: "column", name: "TOTAL" },
    { type: "literal", value: 100 },
  ],
};

const createEvent = (name: string | null): AnalysisEvent =>
  getQueryEventDefinition(
    Lib.createTestQuery(PROVIDER, {
      stages: [
        {
          source: { type: "table", id: ORDERS_ID },
          filters: [TOTAL_ABOVE_100],
        },
      ],
    }),
    name,
  );

const toJson = (event: AnalysisEvent | null) =>
  event !== null
    ? {
        name: event.name,
        conditions: event.conditions.map(Lib.toJsFilterClause),
      }
    : null;

type SetupOpts = {
  value: AnalysisEvent | null;
};

const setup = ({ value }: SetupOpts) => {
  const onChange = jest.fn<void, [AnalysisEvent | null]>();
  const renderWidget = (value: AnalysisEvent | null) => (
    <EventDefinitionWidget
      id="habit.active"
      value={value}
      eventQuery={getTableQuery(PROVIDER, ORDERS_ID)}
      emptyLabel="Any event"
      onChange={onChange}
    />
  );
  const { rerender } = renderWithProviders(renderWidget(value), {
    storeInitialState: STATE,
  });
  const getNextValue = () => checkNotNull(onChange.mock.lastCall)[0];
  const setValue = (newValue: AnalysisEvent | null) =>
    rerender(renderWidget(newValue));
  return { onChange, getNextValue, setValue };
};

describe("EventDefinitionWidget", () => {
  it("shows the empty label without an event, with nothing to remove", () => {
    setup({ value: null });

    expect(screen.getByText("Any event")).toBeInTheDocument();
    expect(screen.queryByLabelText("Remove")).not.toBeInTheDocument();
  });

  it("shows an event's name", () => {
    setup({ value: createEvent("Big orders") });

    expect(screen.getByText("Big orders")).toBeInTheDocument();
  });

  it("names an event without a name after its conditions", () => {
    setup({ value: createEvent(null) });

    expect(screen.getByText("Total is greater than 100")).toBeInTheDocument();
  });

  it("removes the event", async () => {
    const { onChange } = setup({ value: createEvent("Big orders") });

    await userEvent.click(screen.getByLabelText("Remove"));

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(onChange).toHaveBeenCalledWith(null);
  });

  it("opens the event in the editor, and stores what's submitted", async () => {
    const value = createEvent(null);
    const { onChange, getNextValue } = setup({ value });

    await userEvent.click(screen.getByText("Total is greater than 100"));
    await userEvent.clear(screen.getByTestId("event-definition-name"));
    await userEvent.type(
      screen.getByTestId("event-definition-name"),
      "Big orders",
    );
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    expect(onChange).toHaveBeenCalledTimes(1);
    expect(toJson(getNextValue())).toEqual({
      ...toJson(value),
      name: "Big orders",
    });
    expect(
      screen.queryByRole("button", { name: "Done" }),
    ).not.toBeInTheDocument();
  });

  it("stores an unchanged event as it was", async () => {
    const value = createEvent(null);
    const { getNextValue } = setup({ value });

    await userEvent.click(screen.getByText("Total is greater than 100"));
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    expect(toJson(getNextValue())).toEqual(toJson(value));
  });

  it("closes the editor without a change when it's cancelled", async () => {
    const { onChange } = setup({ value: null });

    await userEvent.click(screen.getByText("Any event"));
    expect(screen.getByTestId("event-definition-name")).toBeInTheDocument();
    await userEvent.click(document.body);

    expect(onChange).not.toHaveBeenCalled();
    expect(screen.getByText("Any event")).toBeInTheDocument();
  });

  it("keeps the editor open, with its draft, when it's given the same event again", async () => {
    const { onChange, setValue } = setup({ value: createEvent("Big orders") });
    await userEvent.click(screen.getByText("Big orders"));
    const nameInput = screen.getByTestId("event-definition-name");
    await userEvent.clear(nameInput);
    await userEvent.type(nameInput, "Huge orders");

    setValue(createEvent("Big orders"));

    expect(screen.getByDisplayValue("Huge orders")).toBeInTheDocument();
    expect(onChange).not.toHaveBeenCalled();
  });

  it("closes the editor, dropping its draft, when the value changes some other way", async () => {
    const { onChange, setValue } = setup({ value: createEvent(null) });
    await userEvent.click(screen.getByText("Total is greater than 100"));
    expect(screen.getByTestId("event-definition-name")).toBeInTheDocument();

    setValue(createEvent("Big orders"));

    expect(
      screen.queryByTestId("event-definition-name"),
    ).not.toBeInTheDocument();
    expect(screen.getByText("Big orders")).toBeInTheDocument();
    expect(onChange).not.toHaveBeenCalled();
  });
});
