import type { Version } from "metabase-types/api";

export function getVersionDetails({ tag, date: _date, ...details }: Version) {
  return tag && !/^v\d+\.\d+\.\d+$/.test(tag) ? Object.entries(details) : [];
}
