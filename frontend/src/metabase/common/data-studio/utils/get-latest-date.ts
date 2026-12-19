/**
 * The latest of the given timestamps, compared as points in time rather than
 * as strings, so timestamps with different UTC offsets compare correctly.
 * Returns `undefined` when no timestamp is given or none can be parsed.
 */
export function getLatestDate(
  dates: Iterable<string | null | undefined>,
): string | undefined {
  let latestDate: string | undefined;
  let latestTime = -Infinity;

  for (const date of dates) {
    const time = date ? Date.parse(date) : NaN;
    if (time > latestTime) {
      latestDate = date ?? undefined;
      latestTime = time;
    }
  }
  return latestDate;
}
