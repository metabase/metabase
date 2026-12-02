import {
  type ClickAction,
  type ClickObject,
  isCustomClickAction,
} from "metabase/visualizations/types";
import type * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import { createMockColumn } from "metabase-types/api/mocks";

import {
  ORDERS_EVENT_TABLE,
  getHabitDrill,
  getHabitQuery,
} from "../test-utils";

import { getDrillMode } from "./drill-mode";

const QUERY = getHabitQuery(ORDERS_EVENT_TABLE, SAMPLE_PROVIDER);

const PEOPLE_COLUMN = createMockColumn({ name: "people" });

const BAR_CLICK: ClickObject = {
  column: PEOPLE_COLUMN,
  value: 120,
  dimensions: [{ column: createMockColumn({ name: "periods" }), value: 6 }],
};

const BAR_DRILL = getHabitDrill(QUERY, 6);

type SetupOpts = {
  isValid?: boolean;
};

const setup = ({ isValid = true }: SetupOpts = {}) => {
  const isDrillValid = jest.fn<boolean, [Lib.AnalysisDrill]>(() => isValid);
  const onDrill = jest.fn<void, [Lib.AnalysisDrill]>();
  const mode = getDrillMode({ query: QUERY, isDrillValid, onDrill });
  return { mode, isDrillValid, onDrill };
};

const getTitles = (actions: ClickAction[]) =>
  actions.map((action) =>
    isCustomClickAction(action) ? action.title : undefined,
  );

describe("getDrillMode", () => {
  it("offers to see the people in a clicked cell, and drills to them", () => {
    const { mode, onDrill } = setup();
    const closePopover = jest.fn();

    const actions = mode.actionsForClick(BAR_CLICK);

    expect(getTitles(actions)).toEqual(["See these people"]);
    const [action] = actions;
    if (!isCustomClickAction(action)) {
      throw new Error("Expected a custom click action");
    }
    action.onClick?.({ dispatch: jest.fn(), closePopover });
    expect(closePopover).toHaveBeenCalledTimes(1);
    expect(onDrill).toHaveBeenCalledTimes(1);
    expect(onDrill).toHaveBeenCalledWith(BAR_DRILL);
  });

  it("offers nothing for a cell whose drill isn't valid", () => {
    const { mode, isDrillValid } = setup({ isValid: false });

    expect(mode.actionsForClick(BAR_CLICK)).toEqual([]);
    expect(isDrillValid).toHaveBeenCalledWith(BAR_DRILL);
  });

  it("offers nothing for a click that isn't on a cell", () => {
    const { mode } = setup();

    expect(mode.actionsForClick({ column: PEOPLE_COLUMN, value: 120 })).toEqual(
      [],
    );
  });
});
