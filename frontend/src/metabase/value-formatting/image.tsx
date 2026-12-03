import { t } from "ttag";

import type { ColumnSettings } from "metabase-types/api";

import { getUrlProtocol } from "./url";

export function formatImage(
  value: string,
  { jsx, rich, view_as = "auto" }: ColumnSettings = {},
) {
  const url = String(value);
  const protocol = getUrlProtocol(url);
  const acceptedProtocol = protocol === "http:" || protocol === "https:";
  if (jsx && rich && view_as === "image" && acceptedProtocol) {
    return <img src={url} alt={t`Image at ${url}`} style={{ height: 30 }} />;
  } else {
    return url;
  }
}
