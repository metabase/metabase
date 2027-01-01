import { getBasename } from "metabase/utils/basename";

/**
 * `pathname` relative to the router basename, the form `useLocation()` reports.
 * The router state and `window.location` keep the basename. A pathname outside
 * the basename comes back unchanged.
 */
export function stripBasename(
  pathname: string,
  basename: string = getBasename(),
): string {
  const prefix = basename.replace(/\/+$/, "");
  if (prefix === "") {
    return pathname;
  }
  const isUnderBasename =
    pathname.toLowerCase().startsWith(prefix.toLowerCase()) &&
    (pathname.length === prefix.length || pathname[prefix.length] === "/");
  return isUnderBasename ? pathname.slice(prefix.length) || "/" : pathname;
}
