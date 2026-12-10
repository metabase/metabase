import { t } from "ttag";

import type { FieldSearchInfo } from "metabase-lib";
import * as Lib from "metabase-lib";
import type { FieldId } from "metabase-types/api";

export function canListFieldValues({
  fieldId,
  hasFieldValues,
}: FieldSearchInfo): boolean {
  return fieldId != null && hasFieldValues === "list";
}

/** Whether the field's values are searched rather than listed. Whether the search runs on the server is `canFetchFieldSearchValues`. */
export function canSearchFieldValues({
  searchFieldId,
  hasFieldValues,
}: FieldSearchInfo): boolean {
  return searchFieldId != null && hasFieldValues === "search";
}

/** Whether the field and its search field both have ids, so the server can search the field's values and remap them. */
export function canFetchFieldSearchValues(
  fieldInfo: FieldSearchInfo,
): fieldInfo is FieldSearchInfo & { fieldId: FieldId; searchFieldId: FieldId } {
  return fieldInfo.fieldId != null && fieldInfo.searchFieldId != null;
}

export function canRemapFieldValues(fieldInfo: FieldSearchInfo): boolean {
  return (
    canFetchFieldSearchValues(fieldInfo) &&
    fieldInfo.fieldId !== fieldInfo.searchFieldId
  );
}

export function getStaticPlaceholder(column: Lib.ColumnMetadata) {
  const isID = Lib.isPrimaryKey(column) || Lib.isForeignKey(column);
  const isNumeric = Lib.isNumeric(column);

  if (isID) {
    return t`Enter an ID`;
  } else if (isNumeric) {
    return t`Enter a number`;
  } else {
    return t`Enter some text`;
  }
}

export function getSearchPlaceholder(
  column: Lib.ColumnMetadata,
  searchColumName: string,
) {
  const isID = Lib.isPrimaryKey(column) || Lib.isForeignKey(column);

  if (isID) {
    return t`Search by ${searchColumName} or enter an ID`;
  } else {
    return t`Search by ${searchColumName}`;
  }
}

export function getNothingFoundMessage(searchColumName: string) {
  return t`No matching ${searchColumName} found.`;
}
