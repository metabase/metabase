import { useDisclosure } from "@mantine/hooks";
import { type ReactNode, useId } from "react";
import { t } from "ttag";

import type { IconName } from "metabase-types/api/icon";

import { UnstyledButton } from "../../buttons/UnstyledButton";
import { Icon } from "../../icons/Icon";
import { Group } from "../../layout/Group";
import { Text } from "../../typography/Text";
import { Title } from "../../typography/Title";
import { Box } from "../../utils/Box";
import { Divider } from "../../utils/Divider";
import { Card } from "../Card";

import S from "./TestDataCard.module.css";
import { TestDataRows, type TestDataRowsProps } from "./TestDataRows";
import { TestSql } from "./TestSql";

export interface TestDataCardProps extends Omit<
  TestDataRowsProps,
  "data" | "rowsLabel"
> {
  id?: string;
  name: string;
  icon: IconName;
  description: ReactNode;
  data:
    | TestDataRowsProps["data"]
    | { format: "sql"; sql: string }
    | { format: "fixture"; fixture_id: string };
  rowsLabel?: string;
  renderSql?: (sql: string) => ReactNode;
  collapsible?: boolean;
}

export function TestDataCard({
  id,
  name,
  icon,
  description,
  data,
  renderSql,
  collapsible = false,
  rowsLabel = t`Rows of ${name}`,
  ...rowProps
}: TestDataCardProps) {
  const bodyId = useId();
  const [expanded, { toggle: toggleExpanded }] = useDisclosure(true);
  // A rich caption can contain a fixture link, which must stay outside a button.
  const canCollapse =
    collapsible && data.format !== "fixture" && typeof description === "string";
  const heading = (
    <Group component="span" wrap="nowrap" gap="sm" className={S.heading}>
      <Icon name={icon} aria-hidden c="core-brand" />
      <Text component="span" fw="bold">
        {name}
      </Text>
      <Text component="span" c="text-secondary" ml="auto" ta="end">
        {description}
      </Text>
      {canCollapse && (
        <Icon
          name={expanded ? "chevrondown" : "chevronright"}
          aria-hidden
          c="text-secondary"
        />
      )}
    </Group>
  );
  return (
    <Card
      component="section"
      id={id}
      aria-label={name}
      withBorder
      p={0}
      miw={0}
    >
      <Title order={5} m={0} fw="normal">
        {canCollapse ? (
          <UnstyledButton
            type="button"
            w="100%"
            className={S.toggle}
            aria-expanded={expanded}
            aria-controls={bodyId}
            onClick={toggleExpanded}
          >
            {heading}
          </UnstyledButton>
        ) : (
          heading
        )}
      </Title>
      {data.format !== "fixture" && (
        <Box id={bodyId} hidden={canCollapse && !expanded}>
          {(!canCollapse || expanded) && (
            <>
              <Divider />
              {data.format === "rows" ? (
                <TestDataRows {...rowProps} rowsLabel={rowsLabel} data={data} />
              ) : (
                <Box
                  bg="background_page-secondary"
                  py="var(--test-cell-padding, var(--mantine-spacing-md))"
                  className={S.sql}
                >
                  {renderSql ? renderSql(data.sql) : <TestSql sql={data.sql} />}
                </Box>
              )}
            </>
          )}
        </Box>
      )}
    </Card>
  );
}
