import { t } from "ttag";

import type {
  EntityPickerOptions,
  OmniPickerItem,
} from "metabase/common/components/Pickers";
import { getUnsupportedDatabaseMessage } from "metabase/product-analytics-core";
import type { DatabaseId, TableId } from "metabase-types/api";

type EventTablePickerOptionsArgs = {
  setUpTableIds: ReadonlySet<TableId>;
  /** Whether the user can set up a table in Data Studio. */
  canSetUpTables: boolean;
  unsupportedDatabaseIds: ReadonlySet<DatabaseId>;
};

/**
 * The full data picker's options for event tables. Only someone who can set
 * up a table can pick one that isn't set up; anyone else sees why not. Nobody
 * can pick a table of a database that can't run the analysis. Tables don't
 * live in the root or personal collections, but published ones live in the
 * library.
 */
export const getEventTablePickerOptions = ({
  setUpTableIds,
  canSetUpTables,
  unsupportedDatabaseIds,
}: EventTablePickerOptionsArgs) => {
  const isSetUp = (item: OmniPickerItem) =>
    typeof item.id === "number" && setUpTableIds.has(item.id);
  const isUnsupported = (item: OmniPickerItem) =>
    item.model === "table" &&
    item.database_id !== undefined &&
    unsupportedDatabaseIds.has(item.database_id);
  const isMissingSetUp = (item: OmniPickerItem) =>
    !canSetUpTables && item.model === "table" && !isSetUp(item);
  const options: EntityPickerOptions = {
    hasRootCollection: false,
    hasPersonalCollections: false,
    getItemTooltip: (item) => {
      if (isUnsupported(item)) {
        return getUnsupportedDatabaseMessage();
      }
      return isMissingSetUp(item)
        ? t`This table isn't set up for product analysis. Ask an admin to set it up in Data Studio.`
        : undefined;
    },
  };
  return {
    shouldDisableItem: (item: OmniPickerItem) =>
      isUnsupported(item) || isMissingSetUp(item),
    options,
  };
};
