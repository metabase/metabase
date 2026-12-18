import { DATA_TEST_TYPES, type DataTestType } from "metabase-types/api";

export function isDataTestType(value: string): value is DataTestType {
  return DATA_TEST_TYPES.some((testType) => testType === value);
}
