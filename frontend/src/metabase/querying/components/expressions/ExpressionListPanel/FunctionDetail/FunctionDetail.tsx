import { Children, Fragment, type ReactNode } from "react";
import { t } from "ttag";

import { ExternalLink } from "metabase/common/components/ExternalLink";
import { Markdown } from "metabase/common/components/Markdown";
import { useDocsUrl } from "metabase/common/hooks";
import { getHelpText } from "metabase/querying/expressions";
import { Box, Icon, Stack } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type { Database } from "metabase-types/api";

import {
  HighlightExpressionParts,
  HighlightExpressionSource,
} from "../../HighlightExpression";

import S from "./FunctionDetail.module.css";

const EXAMPLE_PRINT_WIDTH = 40;

const MARKDOWN_COMPONENTS = {
  code(props: { children: ReactNode }) {
    const children = Children.toArray(props.children);
    if (!children.every((child) => typeof child === "string")) {
      return <code>{children}</code>;
    }
    const source = children.join("");
    // descriptions mark argument names as `$name`
    if (source.startsWith("$")) {
      return <code className={S.argName}>{source.slice(1)}</code>;
    }
    return <HighlightExpressionSource inline expression={source} />;
  },
};

type FunctionDetailProps = {
  name: Lib.DefinedClauseName;
  database: Pick<Database, "engine" | "features">;
  reportTimezone?: string;
  isSupported: boolean;
};

export function FunctionDetail({
  name,
  database,
  reportTimezone,
  isSupported,
}: FunctionDetailProps) {
  const helpText = getHelpText(name, database, reportTimezone);
  const { url: docsUrl, showMetabaseLinks } = useDocsUrl(
    helpText?.docsUrl ?? "",
  );
  if (helpText === null) {
    return null;
  }

  const { displayName, args, description, example } = helpText;

  return (
    <Stack
      gap="lg"
      px="xl"
      pb="xl"
      fz="md"
      lh="1.25rem"
      c="text-primary"
      data-testid="expression-list-function-detail"
    >
      {!isSupported && (
        <Box className={S.notice} px="md" py="sm" c="text-secondary">
          {t`This database doesn't support ${displayName}.`}
        </Box>
      )}

      <Box className={S.signature} pb="lg" fz="md" c="text-secondary">
        {displayName}(
        {args.map((arg, index) => (
          <Fragment key={index}>
            <Box component="span" className={S.argName}>
              {arg.name}
            </Box>
            {index < args.length - 1 && ", "}
          </Fragment>
        ))}
        )
      </Box>

      <Box className={S.text}>
        <Markdown components={MARKDOWN_COMPONENTS}>{description}</Markdown>
      </Box>

      {args.length > 0 && (
        <Box className={S.arguments}>
          {args.map((arg, index) => (
            <Fragment key={index}>
              <Box className={S.argName}>{arg.name}</Box>
              <Box className={S.text}>
                <Markdown components={MARKDOWN_COMPONENTS}>
                  {arg.description ?? ""}
                </Markdown>
              </Box>
            </Fragment>
          ))}
        </Box>
      )}

      <Stack gap="sm">
        <Box c="text-secondary">{t`Example`}</Box>
        <HighlightExpressionParts
          expression={example}
          printWidth={EXAMPLE_PRINT_WIDTH}
        />
      </Stack>

      {showMetabaseLinks && (
        <ExternalLink className={S.learnMore} href={docsUrl} target="_blank">
          <Icon name="reference" size={12} />
          {t`Learn more`}
        </ExternalLink>
      )}
    </Stack>
  );
}
