import type {
  OmniPickerItem,
  OmniPickerTableItem,
} from "metabase/common/components/Pickers";
import type { DatabaseId } from "metabase-types/api";

import { getEventTablePickerOptions } from "./event-table-picker-options";

const SET_UP_TABLE: OmniPickerTableItem = {
  model: "table",
  id: 1,
  database_id: 1,
  name: "Events",
};

const OTHER_TABLE: OmniPickerItem = {
  model: "table",
  id: 2,
  database_id: 1,
  name: "Orders",
};

const SCHEMA: OmniPickerItem = {
  model: "schema",
  id: "PUBLIC",
  name: "PUBLIC",
  database_id: 1,
};

type SetupOpts = {
  canSetUpTables: boolean;
  unsupportedDatabaseIds?: DatabaseId[];
};

const setup = ({ canSetUpTables, unsupportedDatabaseIds = [] }: SetupOpts) => {
  const { shouldDisableItem, options } = getEventTablePickerOptions({
    setUpTableIds: new Set([SET_UP_TABLE.id]),
    canSetUpTables,
    unsupportedDatabaseIds: new Set(unsupportedDatabaseIds),
  });
  return {
    shouldDisableItem,
    getItemTooltip: (item: OmniPickerItem) => options.getItemTooltip?.(item),
    options,
  };
};

describe("getEventTablePickerOptions", () => {
  it("disables tables that aren't set up for someone who can't set them up, and says why", () => {
    const { shouldDisableItem, getItemTooltip } = setup({
      canSetUpTables: false,
    });

    expect(shouldDisableItem(OTHER_TABLE)).toBe(true);
    expect(getItemTooltip(OTHER_TABLE)).toBe(
      "This table isn't set up for product analysis. Ask an admin to set it up in Data Studio.",
    );
    expect(shouldDisableItem(SET_UP_TABLE)).toBe(false);
    expect(getItemTooltip(SET_UP_TABLE)).toBeUndefined();
    expect(shouldDisableItem(SCHEMA)).toBe(false);
  });

  it("lets someone who can set up tables pick any table", () => {
    const { shouldDisableItem, getItemTooltip } = setup({
      canSetUpTables: true,
    });

    expect(shouldDisableItem(OTHER_TABLE)).toBe(false);
    expect(getItemTooltip(OTHER_TABLE)).toBeUndefined();
  });

  it("disables the tables of a database that can't run the analysis, for everyone, and says why", () => {
    const { shouldDisableItem, getItemTooltip } = setup({
      canSetUpTables: true,
      unsupportedDatabaseIds: [SET_UP_TABLE.database_id],
    });

    expect(shouldDisableItem(SET_UP_TABLE)).toBe(true);
    expect(getItemTooltip(SET_UP_TABLE)).toBe(
      "This table's database doesn't support this kind of analysis.",
    );
    expect(shouldDisableItem(SCHEMA)).toBe(false);
  });

  it("gives the database as the reason before the missing setup", () => {
    const { getItemTooltip } = setup({
      canSetUpTables: false,
      unsupportedDatabaseIds: [1],
    });

    expect(getItemTooltip(OTHER_TABLE)).toBe(
      "This table's database doesn't support this kind of analysis.",
    );
  });

  it("leaves out the collections tables can't be in", () => {
    const { options } = setup({ canSetUpTables: true });

    expect(options).toMatchObject({
      hasRootCollection: false,
      hasPersonalCollections: false,
    });
    expect(options.hasLibrary).toBeUndefined();
  });
});
