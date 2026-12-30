import { Fragment } from "react";
import { t } from "ttag";

import { ExternalLink } from "metabase/common/components/ExternalLink";
import { useDocsUrl } from "metabase/common/hooks";
import type { HelpText } from "metabase/querying/expressions";
import { Box, Icon } from "metabase/ui";

import { HighlightExpressionParts } from "../HighlightExpression";

import { FunctionMarkdown } from "./FunctionMarkdown";

type FunctionHelpBodyProps = {
  helpText: HelpText;
  printWidth: number;
  classNames: {
    arg: string;
    arguments: string;
    link: string;
    text?: string;
    example?: string;
    exampleTitle?: string;
    linkIcon?: string;
  };
};

export function FunctionHelpBody({
  helpText,
  printWidth,
  classNames,
}: FunctionHelpBodyProps) {
  const { url: docsUrl, showMetabaseLinks } = useDocsUrl(helpText.docsUrl);

  return (
    <>
      <Box className={classNames.text}>
        <FunctionMarkdown argClassName={classNames.arg}>
          {helpText.description}
        </FunctionMarkdown>
      </Box>

      <Box
        className={classNames.arguments}
        data-testid="expression-helper-popover-arguments"
      >
        {helpText.args.map(({ name, description }, index) => (
          <Fragment key={index}>
            <Box className={classNames.arg} data-testid={`arg-${name}-name`}>
              {name}
            </Box>
            <Box
              className={classNames.text}
              data-testid={`arg-${name}-description`}
            >
              <FunctionMarkdown argClassName={classNames.arg}>
                {description ?? ""}
              </FunctionMarkdown>
            </Box>
          </Fragment>
        ))}
      </Box>

      <Box className={classNames.example}>
        <Box className={classNames.exampleTitle}>{t`Example`}</Box>
        <HighlightExpressionParts
          expression={helpText.example}
          printWidth={printWidth}
          data-testid="helptext-example"
        />
      </Box>

      {showMetabaseLinks && (
        <ExternalLink
          className={classNames.link}
          href={docsUrl}
          target="_blank"
        >
          <Icon name="reference" size={12} className={classNames.linkIcon} />
          {t`Learn more`}
        </ExternalLink>
      )}
    </>
  );
}
