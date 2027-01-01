/* eslint-disable @typescript-eslint/no-unsafe-argument, @typescript-eslint/no-unsafe-return -- FIXME: any-typed values */
import slugg from "slugg";

import { getBasename } from "metabase/utils/basename";

export function appendSlug(path: string | number, slug?: string) {
  return slug ? `${path}-${slug}` : String(path);
}

export function appendNameSlug(path: string | number, name?: string | null) {
  return appendSlug(path, name ? slugg(name) : undefined);
}

export function stripSlugs(path: string) {
  return path.replace(/\/(\d+)-[^/?#]*/g, "/$1");
}

export function extractEntityId(slug = "") {
  const id = parseInt(slug, 10);
  return Number.isSafeInteger(id) ? id : undefined;
}

function flattenParam([key, value]: [string, unknown]) {
  if (value instanceof Array) {
    return value.map((p) => [key, p]);
  }
  return [[key, value]];
}

export function extractQueryParams(query: Record<string, unknown>) {
  return Object.entries(query).map(flattenParam).flat();
}

export function getEncodedUrlSearchParams(query: Record<string, unknown>) {
  return extractQueryParams(query)
    .map(([key, value]) => {
      if (value == null) {
        return `${key}=`;
      }
      return `${key}=${encodeURIComponent(value)}`;
    })
    .join("&");
}

export function getSubpathSafeUrl(url: string) {
  const basename = getBasename();
  const normalizedUrl =
    !basename || !url || url.startsWith("/") ? url : `/${url}`;

  return `${basename}${normalizedUrl}`;
}

/**
 * Puts the basename in front of a root-relative `url` (`/x`, not `//x`) that is not already under the basename's
 * path. For links people write, as in markdown: any other URL is returned unchanged.
 */
export function getUrlUnderBasename(url: string) {
  const basename = getBasename();
  if (!basename || !/^\/(?!\/)/.test(url)) {
    return url;
  }
  // the basename is an absolute URL in the embedding SDK
  const origin = /^[a-z][a-z\d+.-]*:\/\/[^/?#]*/i.exec(basename)?.[0] ?? "";
  const path = basename.slice(origin.length);
  const isUnderPath =
    url.startsWith(path) &&
    (url.length === path.length || "/?#".includes(url[path.length]));

  return isUnderPath ? `${origin}${url}` : `${basename}${url}`;
}

/**
 * Metabase can be deployed on a subpath!
 * If you're opening internal links in a new tab, make sure you're using subpath-safe URLs.
 * @see {@link getSubpathSafeUrl}
 */
export const openInNewTab = (url: string) => {
  window.open(url, "_blank");
};

export function parseStringParam(value: unknown): string | undefined {
  return typeof value === "string" ? value : undefined;
}

export function parseIntParam(value: unknown): number | undefined {
  if (typeof value === "string") {
    const number = parseInt(value);
    return Number.isFinite(number) ? number : undefined;
  }
}

export function parseNumberParam(value: unknown): number | undefined {
  if (typeof value === "string") {
    const number = parseFloat(value);
    return Number.isFinite(number) ? number : undefined;
  }
}

export function parseBooleanParam(value: unknown): boolean | undefined {
  switch (value) {
    case "true":
      return true;
    case "false":
      return false;
    default:
      return undefined;
  }
}

export function parseEnumParam<T extends string>(
  value: unknown,
  items: readonly T[],
): T | undefined {
  if (typeof value !== "string") {
    return undefined;
  }
  const item = items.find((item) => item === value);
  return item != null ? item : undefined;
}

/**
 * An empty array means the param is absent (`URLSearchParams.getAll` returns one
 * for a key that is not in the URL), so it parses to `undefined` the way `null`
 * does, keeping "no filter" distinct from "empty filter".
 */
export function parseListParam<T>(
  value: unknown,
  parseItem: (item: unknown) => T | undefined,
): T[] | undefined {
  if (value != null) {
    const array = Array.isArray(value) ? value : [value];
    return array.length > 0
      ? array.map(parseItem).filter((item) => item != null)
      : undefined;
  } else {
    return undefined;
  }
}

export function encodeIfNeeded<T extends object>(
  value: T | string,
  fn: (value: T) => string,
) {
  if (typeof value === "string") {
    return value;
  }
  return fn(value);
}

export function prefixIfNeeded(value: string, prefix: string) {
  if (value === "" || value.startsWith(prefix)) {
    return value;
  }
  return `${prefix}${value}`;
}
