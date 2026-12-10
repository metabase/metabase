import { useState } from "react";
import { match } from "ts-pattern";
import { c, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import CS from "metabase/css/core/index.css";
import {
  Alert,
  Anchor,
  Box,
  Code,
  Flex,
  Icon,
  List,
  Loader,
  Stack,
  Text,
  UnstyledButton,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import type {
  SandboxSourceQuestion,
  SandboxUpgradeFailure,
} from "metabase-types/api";

/** A sentence that follows one about the question the sandbox used, which "It" and "Its" refer to. */
export const getUpgradeFailureReason = (failure: SandboxUpgradeFailure) =>
  match(failure)
    .with(
      { reason: "missing-question" },
      ({ card_id }) => t`It reads question ${card_id}, which no longer exists.`,
    )
    .with({ reason: "circular-reference" }, ({ card_ids }) => {
      const ids = card_ids.join(", ");
      return t`These questions read each other in a circle: ${ids}.`;
    })
    .with({ reason: "missing-snippet" }, ({ tag_name }) => {
      const tag = `{{${tag_name}}}`;
      return t`Its SQL uses ${tag}, and that snippet no longer exists.`;
    })
    .with({ reason: "circular-snippet" }, ({ tag_name }) => {
      const tag = `{{${tag_name}}}`;
      return t`The snippet ${tag} includes itself.`;
    })
    .with({ reason: "undefined-card-tag" }, ({ tag_name }) => {
      const tag = `{{${tag_name}}}`;
      return t`A snippet refers to a question with ${tag}, and the question’s own SQL has no such reference.`;
    })
    .with(
      { reason: "malformed-template" },
      () =>
        t`Its SQL, or the SQL of a snippet it uses, has variables or optional clauses that can’t be read.`,
    )
    .with(
      { reason: "snippet-changes-template" },
      () =>
        t`A snippet changes the question’s variables or optional clauses when its SQL is put in place of its tag, through a comment or “]]” in its text.`,
    )
    .with(
      { reason: "invalid-segment-or-measure" },
      () =>
        t`It uses a segment or a measure that can’t be copied into its query.`,
    )
    .with(
      { reason: "column-types-mismatch" },
      () =>
        t`It returns a column whose type differs from the type of the table’s column of the same name.`,
    )
    .with(
      { reason: "other-database" },
      () => t`It queries a database other than the table’s.`,
    )
    .with(
      { reason: "unexpected-error" },
      () => t`An unexpected error stopped the copy.`,
    )
    .exhaustive();

type SandboxUpgradeFailureAlertProps = {
  /** `undefined` while the reason loads, and when it can't be loaded. */
  failure: SandboxUpgradeFailure | undefined;
  /** Why the reason can't be loaded. */
  failureError?: string;
  isLoadingFailure?: boolean;
  isCopying: boolean;
  onCopyAgain: (question: SandboxSourceQuestion) => void;
};

export const SandboxUpgradeFailureAlert = ({
  failure,
  failureError,
  isLoadingFailure = false,
  isCopying,
  onCopyAgain,
}: SandboxUpgradeFailureAlertProps) => {
  const question = failure?.source_question;

  return (
    <Alert
      color="error"
      icon={<Icon name="warning" />}
      title={t`This sandbox needs a query`}
    >
      <Stack gap="sm" align="flex-start">
        <Text>
          {t`Sandboxes now keep their own copies of the questions they use. During the upgrade, we couldn’t copy the question this sandbox was based on, so this group can’t view this table until you repair the sandbox.`}
        </Text>
        {isLoadingFailure && <Loader size="sm" />}
        {failureError != null && (
          <>
            <Text>{t`We couldn’t load the reason the copy failed.`}</Text>
            <Text c="text-secondary">{failureError}</Text>
          </>
        )}
        {failure != null && (
          <>
            <Text>
              {question != null
                ? c("{0} is the name of a question")
                    .jt`The question was ${<QuestionLink key="question" question={question} />}.`
                : t`The question has since been deleted.`}{" "}
              {getUpgradeFailureReason(failure)}
            </Text>
            <ErrorDetails message={failure.message} />
          </>
        )}
        {(failure != null || failureError != null) && (
          <Box>
            <Text>{t`To repair this sandbox, do one of the following, then save your changes:`}</Text>
            <List withPadding>
              {question != null && (
                <List.Item>
                  {c(
                    "{0} is the name of a question, {1} is a button labeled “copy it again”",
                  )
                    .jt`Edit ${<QuestionLink key="question" question={question} />} to fix the problem, then ${(
                    <CopyAgainButton
                      key="copy"
                      isCopying={isCopying}
                      onClick={() => onCopyAgain(question)}
                    />
                  )}.`}
                </List.Item>
              )}
              <List.Item>
                {c("{0} is the label of a button, “New query”")
                  .jt`Write a new query with ${<strong key="label">{t`New query`}</strong>}.`}
              </List.Item>
              <List.Item>
                {c(
                  "{0} is the label of an option, “Filter by a column in the table”",
                )
                  .jt`Choose ${<strong key="label">{t`Filter by a column in the table`}</strong>}. The group will see every column in the table, including any the question left out.`}
              </List.Item>
            </List>
          </Box>
        )}
      </Stack>
    </Alert>
  );
};

/** Opens in a new tab, so that the page's unsaved permission changes stay. */
const QuestionLink = ({ question }: { question: SandboxSourceQuestion }) => (
  <Link to={Urls.card(question)} target="_blank" variant="brand">
    {question.name}
  </Link>
);

type CopyAgainButtonProps = {
  isCopying: boolean;
  onClick: () => void;
};

const CopyAgainButton = ({ isCopying, onClick }: CopyAgainButtonProps) => (
  <Anchor
    component="button"
    type="button"
    c={isCopying ? "text-disabled" : undefined}
    disabled={isCopying}
    aria-busy={isCopying}
    onClick={onClick}
  >
    {c("Ends the sentence “Edit the question to fix the problem, then …”")
      .t`copy it again`}
    {isCopying && <Loader size="xs" ml="xs" display="inline-block" />}
  </Anchor>
);

const ErrorDetails = ({ message }: { message: string }) => {
  const [isExpanded, setIsExpanded] = useState(false);

  return (
    <Stack gap="xs" w="100%" align="flex-start">
      <UnstyledButton
        aria-expanded={isExpanded}
        onClick={() => setIsExpanded(!isExpanded)}
      >
        <Flex component="span" align="center" gap="xs">
          <Icon
            name={isExpanded ? "chevrondown" : "chevronright"}
            size={12}
            aria-hidden
          />
          <Text component="span">{t`Error details`}</Text>
        </Flex>
      </UnstyledButton>
      {isExpanded && (
        <Code block w="100%" className={CS.textPreWrap}>
          {message}
        </Code>
      )}
    </Stack>
  );
};
