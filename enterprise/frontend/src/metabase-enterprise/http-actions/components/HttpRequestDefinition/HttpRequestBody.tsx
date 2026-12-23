import { match } from "ts-pattern";
import { t } from "ttag";

import { MetadataCard } from "metabase/common/data-studio/components/AboutSidebar/MetadataCard";
import { MetadataRow } from "metabase/common/data-studio/components/AboutSidebar/MetadataRow";
import { DataTestSection } from "metabase/common/data-studio/components/DataTestSection";
import type { HttpActionBody, HttpRequestMethod } from "metabase-types/api";

import { toIndentedJson } from "../../utils";
import { CodeField } from "../HttpDefinitionParts";

import { HttpRequestEntryList } from "./HttpRequestEntryList";

type HttpRequestBodyProps = {
  method: HttpRequestMethod;
  body: HttpActionBody | undefined;
};

export function HttpRequestBody({
  method,
  body = { type: "none" },
}: HttpRequestBodyProps) {
  const { label, description } = getBodyTypes(method)[body.type];

  return (
    <DataTestSection label={t`Body`} description={description}>
      <MetadataCard withConnector={false}>
        <MetadataRow icon="document" muted={body.type === "none"}>
          {label}
        </MetadataRow>
        {body.type === "form" && (
          <HttpRequestEntryList
            entries={body.content}
            icon="list"
            emptyMessage={t`No form fields`}
          />
        )}
      </MetadataCard>
      {match(body)
        .with({ type: "json" }, ({ content }) => (
          <CodeField
            value={toIndentedJson(content)}
            label={t`JSON body`}
            language="json"
          />
        ))
        .with({ type: "text" }, ({ content }) => (
          <CodeField value={content} label={t`Text body`} language="text" />
        ))
        .with({ type: "form" }, { type: "none" }, () => null)
        .exhaustive()}
    </DataTestSection>
  );
}

/** What the row of a body of each type says, and the section's description of it. */
function getBodyTypes(
  method: HttpRequestMethod,
): Record<HttpActionBody["type"], { label: string; description?: string }> {
  return {
    json: {
      label: t`JSON`,
      description: t`Sent as JSON. A value that is only a placeholder keeps its type, so a number stays a number. A missing optional value leaves its key out.`,
    },
    form: { label: t`Form`, description: t`Sent URL-encoded, as a form.` },
    text: { label: t`Text`, description: t`Sent as plain text, as it is.` },
    none: {
      label:
        method === "GET" ? t`A GET request can't have a body.` : t`No body`,
    },
  };
}
