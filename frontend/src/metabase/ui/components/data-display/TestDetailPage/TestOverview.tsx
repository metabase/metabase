import { type ReactNode, useState } from "react";
import { msgid, ngettext, t } from "ttag";

import { Button } from "../../buttons/Button";
import { Group } from "../../layout";
import { Text } from "../../typography/Text";
import { Card } from "../Card";
import { TestDataCard, type TestDataCardProps } from "../TestDataCard";
import { getTestExpectationAnchor } from "../test-navigation";

import { TestDetailSection } from "./TestDetailPage";
import { TestOverviewRun, type TestOverviewRunProps } from "./TestOverviewRun";

type Data = TestDataCardProps["data"];
type Input = Data & {
  caption?: ReactNode;
  table: { schema?: string | null; name: string };
};
type Expectation =
  | ({ type: "equals"; name: string } & Exclude<Data, { format: "fixture" }>)
  | { type: "empty"; name: string; sql: string };

export interface TestOverviewDefinition {
  description?: string | null;
  now?: string | { time: string; timezone: string | null } | null;
  inputs?: readonly (Input | undefined)[];
  expectations?: readonly (Expectation | undefined)[];
}

export interface TestOverviewProps extends Pick<
  TestOverviewRunProps,
  "lastRun" | "runAction" | "warning"
> {
  test: TestOverviewDefinition;
  renderSql?: TestDataCardProps["renderSql"];
}

export function TestOverview({ test, renderSql, ...run }: TestOverviewProps) {
  const { description, now, inputs, expectations } = test;
  return (
    <>
      {description?.trim() && (
        <TestDetailSection title={t`Description`}>
          <Text c="text-secondary" style={{ whiteSpace: "pre-wrap" }}>
            {description}
          </Text>
        </TestDetailSection>
      )}
      <TestOverviewRun
        {...run}
        description={t`Runs the query on the test data and checks the rows it returns. The real tables aren't touched.`}
      />
      {now && (
        <TestCurrentTime
          time={typeof now === "string" ? now : now.time}
          timezone={typeof now === "string" ? null : now.timezone}
          description={t`The query reads this as the current time, so relative dates, such as "last 30 days", count from it. SQL written in this test reads the real current time.`}
        />
      )}
      <TestDetailSection
        title={t`Inputs`}
        description={t`The query reads this test data instead of the real tables.`}
      >
        {!inputs?.length && (
          <Text c="text-secondary">
            {inputs ? t`No input tables` : t`Inputs unavailable`}
          </Text>
        )}
        {inputs?.map((input, index) => {
          if (!input) {
            return (
              <Text key={index} c="text-secondary">{t`Input unavailable`}</Text>
            );
          }
          const { schema, name } = input.table;
          const table = schema ? `${schema}.${name}` : name;
          return (
            <OverviewCard
              key={table}
              name={table}
              icon="table2"
              description={input.caption ?? inputCaption(input)}
              data={input}
              renderSql={renderSql}
            />
          );
        })}
      </TestDetailSection>
      <TestDetailSection
        title={t`Output`}
        description={t`Checks on the rows the query returns.`}
      >
        {!expectations?.length && (
          <Text c="text-secondary">
            {expectations ? t`No expectations` : t`Expectations unavailable`}
          </Text>
        )}
        {expectations?.map((check, index) => {
          if (!check) {
            return (
              <Text
                key={index}
                c="text-secondary"
              >{t`Expectation unavailable`}</Text>
            );
          }
          return (
            <OverviewCard
              key={check.name}
              id={getTestExpectationAnchor(check.name)}
              name={check.name}
              icon="list"
              description={expectationCaption(check)}
              data={
                check.type === "empty"
                  ? { format: "sql", sql: check.sql }
                  : check
              }
              renderSql={renderSql}
            />
          );
        })}
      </TestDetailSection>
    </>
  );
}

function inputCaption(input: Input) {
  switch (input.format) {
    case "sql":
      return t`Rows returned by a query`;
    case "fixture":
      return t`Shared fixture`;
    case "rows": {
      const count = input.rows.length;
      return ngettext(msgid`${count} row`, `${count} rows`, count);
    }
  }
}

function expectationCaption(check: Expectation) {
  if (check.type === "empty") {
    return t`This query must return no rows`;
  }
  return check.format === "sql"
    ? t`Match the rows returned by this query`
    : t`Must hold exactly these rows`;
}

function OverviewCard(props: TestDataCardProps) {
  const [pages, setPages] = useState(1);
  return (
    <TestDataCard
      {...props}
      collapsible
      showColumnTypes
      preview={{
        maxRows: 50 * pages,
        maxColumns: 20 * pages,
        truncatedLabel: (
          <Button
            variant="subtle"
            size="compact-sm"
            onClick={() => setPages(pages + 1)}
          >
            {t`Show more`}
          </Button>
        ),
      }}
    />
  );
}

type TestCurrentTimeProps = {
  time: string;
  timezone: string | null;
  description: string;
};

export function TestCurrentTime({
  time,
  timezone,
  description,
}: TestCurrentTimeProps) {
  return (
    <TestDetailSection title={t`Current time`} description={description}>
      <Card withBorder px="lg" py="md">
        <Group gap="sm">
          <Text>{time}</Text>
          {timezone != null && <Text c="text-secondary">{timezone}</Text>}
        </Group>
      </Card>
    </TestDetailSection>
  );
}
