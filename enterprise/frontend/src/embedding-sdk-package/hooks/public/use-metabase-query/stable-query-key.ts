export const stableStringifyQuery = (query: unknown) =>
  JSON.stringify(sortQueryObject(query));

function sortQueryObject(value: unknown): unknown {
  // a date has no entries; left as it is, `JSON.stringify` writes its ISO string, as RTK Query's keys do
  if (value === null || typeof value !== "object" || value instanceof Date) {
    return value;
  }

  if (Array.isArray(value)) {
    return value.map(sortQueryObject);
  }

  return Object.fromEntries(
    Object.entries(value)
      .sort(([keyA], [keyB]) => keyA.localeCompare(keyB))
      .map(([key, value]) => [key, sortQueryObject(value)]),
  );
}
