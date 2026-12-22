import userEvent from "@testing-library/user-event";

import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  fireEvent,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
} from "__support__/ui";
import { selectMetadataProvider } from "metabase/metadata-store";
import { checkNotNull } from "metabase/utils/types";
import * as Lib from "metabase-lib";
import type { AnalysisEvent } from "metabase-lib/analysis";
import type { TestFilterSpec } from "metabase-types/api";
import {
  ORDERS_ID,
  PRODUCTS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  addEventConditions,
  areEventsEqual,
  getConditionsName,
  getQueryEventDefinition,
} from "../../event-definition";
import { type EventNames, addEventNameFilter } from "../../event-names";
import { SegmentDragProvider, useSegmentDraggable } from "../../segment-drag";
import type { SegmentItem } from "../../segments";
import {
  createEventNameFilter,
  createEventNames,
  dragTo,
  getTableQuery,
} from "../../test-utils";

import { EventDefinitionWidget } from "./EventDefinitionWidget";

const DATABASE = createSampleDatabase();

const STATE = createMockState({
  entities: createMockEntitiesState({ databases: [DATABASE] }),
});

const PROVIDER = selectMetadataProvider(STATE, DATABASE.id);

const EVENT_QUERY = getTableQuery(PROVIDER, ORDERS_ID);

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

type SetupOpts = {
  value: AnalysisEvent | null;
  eventQuery?: Lib.Query;
  eventNames?: EventNames | null;
};

const setup = ({
  value,
  eventQuery = EVENT_QUERY,
  eventNames = null,
}: SetupOpts) => {
  const onChange = jest.fn<void, [AnalysisEvent | null]>();
  const renderWidget = (value: AnalysisEvent | null) => (
    <EventDefinitionWidget
      id="habit.active"
      value={value}
      eventQuery={eventQuery}
      eventNames={eventNames}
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

  it("names an event of one event name after it, and shows that name in the editor", async () => {
    const eventQuery = getTableQuery(PROVIDER, PRODUCTS_ID);
    setup({
      eventQuery,
      eventNames: createEventNames(eventQuery, [["log_in"]]),
      value: getQueryEventDefinition(
        Lib.createTestQuery(PROVIDER, {
          stages: [
            {
              source: { type: "table", id: PRODUCTS_ID },
              filters: [createEventNameFilter("log_in")],
            },
          ],
        }),
        null,
      ),
    });

    await userEvent.click(screen.getByText("Log in"));

    expect(screen.getByTestId("event-definition-name")).toHaveTextContent(
      "Log in",
    );
    expect(screen.getByTestId("filter-pill")).toHaveTextContent(
      "Category is log_in",
    );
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
    expect(
      areEventsEqual(EVENT_QUERY, getNextValue(), {
        ...value,
        name: "Big orders",
      }),
    ).toBe(true);
    expect(
      screen.queryByRole("button", { name: "Done" }),
    ).not.toBeInTheDocument();
  });

  it("stores an unchanged event as it was", async () => {
    const value = createEvent(null);
    const { getNextValue } = setup({ value });

    await userEvent.click(screen.getByText("Total is greater than 100"));
    await userEvent.click(screen.getByRole("button", { name: "Done" }));

    expect(areEventsEqual(EVENT_QUERY, getNextValue(), value)).toBe(true);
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

type DraggableProps = {
  item: SegmentItem;
};

const Draggable = ({ item }: DraggableProps) => {
  const { setNodeRef, listeners } = useSegmentDraggable(item);
  return (
    <div ref={setNodeRef} {...listeners}>
      Draggable
    </div>
  );
};

describe("dragging onto EventDefinitionWidget", () => {
  const eventQuery = getTableQuery(PROVIDER, PRODUCTS_ID);
  const eventNames = createEventNames(eventQuery, [["log_in"], ["signup"]]);
  const LOG_IN: AnalysisEvent = getQueryEventDefinition(
    addEventNameFilter(eventQuery, eventNames.column, "log_in"),
    null,
  );
  const SEGMENT_ITEM: SegmentItem = { type: "segment", segmentId: 7 };
  const SIGNUP_ITEM: SegmentItem = {
    type: "event-name",
    column: eventNames.column,
    value: "signup",
  };

  const setupDrag = (item: SegmentItem, value: AnalysisEvent | null) => {
    mockGetBoundingClientRect({ right: 200, bottom: 200 });
    const onChange = jest.fn<void, [AnalysisEvent | null]>();
    renderWithProviders(
      <SegmentDragProvider>
        <Draggable item={item} />
        <EventDefinitionWidget
          id="habit.active"
          value={value}
          eventQuery={eventQuery}
          eventNames={eventNames}
          emptyLabel="Any event"
          onChange={onChange}
        />
      </SegmentDragProvider>,
      { storeInitialState: STATE },
    );
    dragTo(screen.getByText("Draggable"), 50, 50);
    return { onChange };
  };

  afterEach(() => {
    jest.restoreAllMocks();
  });

  it.each([
    ["a segment without an event", SEGMENT_ITEM, null, "use this segment"],
    ["a segment onto an event", SEGMENT_ITEM, LOG_IN, "add a condition"],
    ["an event name without an event", SIGNUP_ITEM, null, "use this event"],
    ["an event name onto an event", SIGNUP_ITEM, LOG_IN, "add this event"],
  ])(
    "says what a drop would do for %s",
    async (_description, item, value, action) => {
      setupDrag(item, value);

      expect(await screen.findByText(`Drop to ${action}`)).toBeInTheDocument();
    },
  );

  it("adds a dropped event name to the event", async () => {
    const { onChange } = setupDrag(SIGNUP_ITEM, LOG_IN);
    await screen.findByText("Drop to add this event");

    fireEvent.mouseUp(document);

    await waitFor(() => expect(onChange).toHaveBeenCalledTimes(1));
    const event = checkNotNull(checkNotNull(onChange.mock.lastCall)[0]);
    expect(
      getConditionsName(addEventConditions(eventQuery, event), eventNames),
    ).toBe("Log in or Signup");
  });
});
