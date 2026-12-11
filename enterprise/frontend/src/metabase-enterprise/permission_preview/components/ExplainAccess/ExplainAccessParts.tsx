import { type ReactNode, useState } from "react";
import { t } from "ttag";

import { SidesheetCard } from "metabase/common/components/Sidesheet";
import {
  Box,
  Ellipsified,
  Flex,
  Icon,
  List,
  Text,
  type TextProps,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";
import type { IconName } from "metabase-types/api";

import type { PreviewTarget } from "../types";

import S from "./ExplainAccess.module.css";
import type { Verdict } from "./explain";
import type { ValueStatus } from "./labels";

type SheetTextProps = TextProps & { children?: ReactNode };

/** 14px on a 20px line, the panel's text */
export function BodyText(props: SheetTextProps) {
  return <Text lh="1.25rem" c="text-primary" {...props} />;
}

/** 12px on a 16px line, the second line of a row */
export function SmallText(props: SheetTextProps) {
  return <Text fz="sm" lh="1rem" c="text-secondary" {...props} />;
}

interface SheetCardProps {
  title?: string;
  /** The ⓘ beside the title: what the card's permission means */
  info?: { label: string; text: string };
  children: ReactNode;
}

export function SheetCard({ title, info, children }: SheetCardProps) {
  return (
    <SidesheetCard
      title={
        title && (
          <Flex component="span" align="center" gap="sm">
            {title}
            {info && (
              <Tooltip multiline w="20rem" label={info.text}>
                <UnstyledButton
                  display="flex"
                  c="text-secondary"
                  aria-label={info.label}
                >
                  <Icon name="info" />
                </UnstyledButton>
              </Tooltip>
            )}
          </Flex>
        )
      }
    >
      <Box my="-sm">{children}</Box>
    </SidesheetCard>
  );
}

interface RowProps {
  /** A grey word before the name, like "Collection" */
  label?: string;
  name: string;
  /** The database after a table's name, dimmed; it is cut before the name */
  database?: string;
  /** The second line: where the value comes from */
  detail?: string | null;
  /** Lines under the row, such as how the table's database connects */
  note?: ReactNode;
  /** A 16px slot, so rows line up under rows that open */
  hasChevronSlot?: boolean;
  children?: ReactNode;
}

/** A row of a card: the name on the left, the status on the right */
export function Row({
  label,
  name,
  database,
  detail,
  note,
  hasChevronSlot,
  children,
}: RowProps) {
  return (
    <Box py="sm">
      <Flex gap="sm" align="flex-start" wrap="nowrap">
        {hasChevronSlot && <Box w="1rem" flex="none" />}
        <Box flex={1} miw={0}>
          <Flex gap="sm" align="baseline" wrap="nowrap">
            {label && <BodyText c="text-secondary">{label}</BodyText>}
            <RowName name={name} database={database} />
          </Flex>
          {detail && (
            <Ellipsified fz="sm" lh="1rem" c="text-secondary">
              {detail}
            </Ellipsified>
          )}
        </Box>
        {children}
      </Flex>
      {note}
    </Box>
  );
}

type RowNameProps = Pick<RowProps, "name" | "database">;

/** A row's name, and a table's database. Whichever is cut off shows both in a tooltip. */
function RowName({ name, database }: RowNameProps) {
  const tooltip = database ? `${name} · ${database}` : name;

  return (
    <>
      <Ellipsified
        flex="0 1 auto"
        miw={0}
        fz="md"
        lh="1.25rem"
        c="text-primary"
        tooltip={tooltip}
      >
        {name}
      </Ellipsified>
      {database && (
        <Ellipsified
          // Takes only the room the name leaves: shrinking both cuts the name too
          flex="1 1 0"
          miw={0}
          fz="sm"
          lh="1rem"
          c="text-secondary"
          tooltip={tooltip}
        >
          {`· ${database}`}
        </Ellipsified>
      )}
    </>
  );
}

export function Status({ status }: { status: ValueStatus }) {
  return (
    <Flex align="center" gap="sm" wrap="nowrap" flex="none">
      {status.icon && <Icon name={status.icon} c={status.color} />}
      <BodyText
        c={status.icon ? "text-primary" : "text-secondary"}
        data-testid="status-label"
      >
        {status.label}
      </BodyText>
    </Flex>
  );
}

interface StatusButtonProps {
  status: ValueStatus;
  /** The row's name, which tells one row's status button from another's */
  rowName: string;
  onClick: () => void;
}

/** A status that opens the reason for it */
export function StatusButton({ status, rowName, onClick }: StatusButtonProps) {
  return (
    <UnstyledButton
      display="flex"
      mih="1.5rem"
      flex="none"
      aria-label={`${rowName}: ${status.label}`}
      onClick={onClick}
    >
      <Flex align="center" gap="sm" wrap="nowrap">
        <Status status={status} />
        <Icon name="chevronright" c="text-secondary" />
      </Flex>
    </UnstyledButton>
  );
}

interface ToggleRowProps {
  name: string;
  database?: string;
  /** The status of a row that opens, always shown */
  status?: ReactNode;
  /** The value of a fold, shown while it is closed: the rows inside say the rest */
  summary?: ReactNode;
  initiallyOpen?: boolean;
  children: ReactNode;
}

/** A row that opens its content, 24px in as a tree */
export function ToggleRow({
  name,
  database,
  status,
  summary,
  initiallyOpen = false,
  children,
}: ToggleRowProps) {
  const [isOpen, setIsOpen] = useState(initiallyOpen);

  return (
    <>
      <div className={S.toggleRow}>
        <UnstyledButton
          className={S.toggleButton}
          aria-expanded={isOpen}
          onClick={() => setIsOpen((current) => !current)}
        >
          <Icon
            name={isOpen ? "chevrondown" : "chevronright"}
            c="text-secondary"
          />
          <RowName name={name} database={database} />
        </UnstyledButton>
        {status}
        {!isOpen && summary}
      </div>
      {isOpen && <Box pl="xl">{children}</Box>}
    </>
  );
}

const VERDICT_ICONS: Record<
  Verdict["kind"],
  { name: IconName; color: ValueStatus["color"] }
> = {
  error: { name: "close", color: "feedback-negative" },
  success: { name: "check", color: "feedback-positive" },
  filtered: { name: "permissions_limited", color: "core-brand" },
  warning: { name: "warning", color: "feedback-warning" },
  unknown: { name: "question", color: "text-secondary" },
};

export function VerdictView({ verdict }: { verdict: Verdict }) {
  const icon = VERDICT_ICONS[verdict.kind];
  return (
    <Flex gap="sm" align="flex-start" wrap="nowrap">
      <Icon name={icon.name} c={icon.color} mt="0.125rem" flex="none" />
      <Box miw={0}>
        <BodyText fw="bold" style={{ overflowWrap: "anywhere" }}>
          {verdict.kind === "unknown" ? (
            <TextWithExamples
              text={verdict.text}
              intro={verdict.examplesIntro}
            />
          ) : (
            verdict.text
          )}
        </BodyText>
        {verdict.kind === "unknown" && (
          <BodyText c="text-secondary" mt="sm">
            {t`Check the preview to see what they get.`}
          </BodyText>
        )}
      </Box>
    </Flex>
  );
}

interface TextWithExamplesProps {
  text: string;
  intro: string;
}

/** A sentence with the ⓘ after it, which never wraps to a line of its own */
function TextWithExamples({ text, intro }: TextWithExamplesProps) {
  // Only the last character: a whole word, or a sentence without spaces, couldn't break
  const lastCharacterStart = text.search(/\P{Mark}\p{Mark}*$/u);

  return (
    <>
      {text.slice(0, lastCharacterStart)}
      <span style={{ whiteSpace: "nowrap" }}>
        {text.slice(lastCharacterStart)}
        <UnknownExamples intro={intro} />
      </span>
    </>
  );
}

/** The ⓘ after an unknown verdict: some of what the settings can't answer */
function UnknownExamples({ intro }: { intro: string }) {
  return (
    <Tooltip
      multiline
      w="20rem"
      position="bottom"
      label={
        <>
          {intro}
          {/* List items set their own color, which is unreadable on the tooltip */}
          <List size="sm" mt="sm" styles={{ item: { color: "inherit" } }}>
            <List.Item>{t`is written in SQL`}</List.Item>
            <List.Item>{t`uses another saved question, model, or metric`}</List.Item>
            <List.Item>{t`reads a table that uses a saved SQL question as its row and column security rule`}</List.Item>
            <List.Item>{t`includes data from Usage analytics`}</List.Item>
            <List.Item>{t`reads a table that's been removed from the database`}</List.Item>
          </List>
        </>
      }
    >
      <UnstyledButton
        display="inline-flex"
        ml="xs"
        c="text-secondary"
        aria-label={t`About results we can't tell`}
        style={{ verticalAlign: "text-bottom" }}
      >
        <Icon name="info" />
      </UnstyledButton>
    </Tooltip>
  );
}

interface ItemLineProps {
  name: string;
  icon: IconName;
  /** A table's database, dimmed after its name */
  database?: string;
  target: PreviewTarget;
}

/** What the panel explains: its name wraps, with the person under it */
export function ItemLine({ name, icon, database, target }: ItemLineProps) {
  const viewer =
    target.kind === "user"
      ? t`as ${target.user.common_name}`
      : t`as a member of ${target.group.name}`;

  return (
    <Flex gap="sm" align="flex-start" wrap="nowrap">
      <Icon name={icon} c="text-secondary" mt="xxs" flex="none" />
      <Box miw={0}>
        <Text component="div" fz="lg" fw="bold" lh="1.375rem" c="text-primary">
          <span style={{ overflowWrap: "anywhere" }}>{name}</span>
          {database && (
            <Text component="span" c="text-secondary">{` · ${database}`}</Text>
          )}
        </Text>
        <SmallText>{viewer}</SmallText>
      </Box>
    </Flex>
  );
}
