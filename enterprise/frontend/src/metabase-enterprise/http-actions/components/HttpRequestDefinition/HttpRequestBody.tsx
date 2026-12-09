import { match } from "ts-pattern";
import { t } from "ttag";

import { MetadataCard } from "metabase/common/data-studio/components/AboutSidebar/MetadataCard";
import { MetadataRow } from "metabase/common/data-studio/components/AboutSidebar/MetadataRow";
import { DataTestSection } from "metabase/common/data-studio/components/DataTestSection";
import { Stack, Text } from "metabase/ui";
import type { HttpActionBody, HttpRequestMethod } from "metabase-types/api";

import { toIndentedJson } from "../../utils";
import { CodeField } from "../HttpDefinitionParts";

import { HttpRequestEntryList } from "./HttpRequestEntryList";

// a constant, as `\{` in a template literal loses its backslash
const ESCAPED_OPEN_BRACES = "\\{{";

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
        .with({ type: "graphql" }, ({ query, variables }) => (
          <Stack gap="md">
            <Stack gap="xs">
              <Text fw="bold">{t`Query`}</Text>
              <CodeField
                value={query}
                label={t`GraphQL query`}
                language="graphql"
              />
            </Stack>
            <Stack gap="xs">
              <Text fw="bold">{t`Variables`}</Text>
              <CodeField
                value={variables !== undefined ? toIndentedJson(variables) : ""}
                label={t`GraphQL variables`}
                language="json"
              />
            </Stack>
          </Stack>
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
  const escapeHelp = t`Write ${ESCAPED_OPEN_BRACES} for a literal {{.`;
  return {
    json: {
      label: t`JSON`,
      description: `${t`Sent as JSON. A value that is only a placeholder keeps its type, so a number stays a number. A missing optional value leaves its key out.`} ${escapeHelp}`,
    },
    form: {
      label: t`Form`,
      description: `${t`Sent URL-encoded, as a form.`} ${escapeHelp}`,
    },
    text: {
      label: t`Text`,
      description: `${t`Sent as plain text, as it is.`} ${escapeHelp}`,
    },
    graphql: {
      label: t`GraphQL`,
      description: `${t`Sent as JSON. The query is sent as written, so pass values to it as $name variables, which are filled in as a JSON body is.`} ${t`In the variables, write ${ESCAPED_OPEN_BRACES} for a literal {{.`}`,
    },
    none: {
      label:
        method === "GET" ? t`A GET request can't have a body.` : t`No body`,
    },
  };
}
