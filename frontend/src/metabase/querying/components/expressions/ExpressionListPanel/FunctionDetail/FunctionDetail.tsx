import { Children, Fragment, type ReactNode } from "react";
import { t } from "ttag";

import { ExternalLink } from "metabase/common/components/ExternalLink";
import { Markdown } from "metabase/common/components/Markdown";
import { useDocsUrl } from "metabase/common/hooks";
import { getHelpText } from "metabase/querying/expressions";
import { Icon } from "metabase/ui";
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

/** The signature, description, arguments, example and docs link of a function. */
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
  if (helpText == null) {
    return null;
  }

  const { displayName, args, description, example } = helpText;

  return (
    <div className={S.detail} data-testid="expression-list-function-detail">
      {!isSupported && (
        <div className={S.notice}>
          {t`This database doesn't support ${displayName}.`}
        </div>
      )}

      <div className={S.signature}>
        {displayName}(
        {args.map((arg, index) => (
          <Fragment key={index}>
            <span className={S.argName}>{arg.name}</span>
            {index < args.length - 1 && ", "}
          </Fragment>
        ))}
        )
      </div>

      <div className={S.text}>
        <Markdown components={MARKDOWN_COMPONENTS}>{description}</Markdown>
      </div>

      {args.length > 0 && (
        <div className={S.arguments}>
          {args.map((arg, index) => (
            <Fragment key={index}>
              <div className={S.argName}>{arg.name}</div>
              <div className={S.text}>
                <Markdown components={MARKDOWN_COMPONENTS}>
                  {arg.description ?? ""}
                </Markdown>
              </div>
            </Fragment>
          ))}
        </div>
      )}

      <div className={S.example}>
        <div className={S.exampleTitle}>{t`Example`}</div>
        <HighlightExpressionParts
          expression={example}
          printWidth={EXAMPLE_PRINT_WIDTH}
        />
      </div>

      {showMetabaseLinks && (
        <ExternalLink className={S.learnMore} href={docsUrl} target="_blank">
          <Icon name="reference" size={12} />
          {t`Learn more`}
        </ExternalLink>
      )}
    </div>
  );
}
