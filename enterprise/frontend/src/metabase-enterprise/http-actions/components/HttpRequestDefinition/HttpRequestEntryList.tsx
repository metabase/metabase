import { MetadataRow } from "metabase/common/data-studio/components/AboutSidebar/MetadataRow";
import type { IconName } from "metabase-types/api";

import { NamedValueRow } from "../HttpDefinitionParts";

type HttpRequestEntryListProps = {
  /** Templates by name. */
  entries?: Record<string, string>;
  icon: IconName;
  emptyMessage: string;
};

/** The rows of a card of names and templates: query parameters, headers or form fields. */
export function HttpRequestEntryList({
  entries = {},
  icon,
  emptyMessage,
}: HttpRequestEntryListProps) {
  const rows = Object.entries(entries);
  if (rows.length === 0) {
    return (
      <MetadataRow icon={icon} muted>
        {emptyMessage}
      </MetadataRow>
    );
  }
  return rows.map(([name, value]) => (
    <NamedValueRow key={name} icon={icon} name={name} value={value} />
  ));
}
