import { useTranslateContent } from "metabase/content-translation/hooks";
import {
  getColumnTitle,
  getRowValue,
  renderValue,
} from "metabase/detail-view/utils";
import { Flex, Group, Stack, Text, rem } from "metabase/ui";
import { getColumnKey } from "metabase-lib/v1/queries/utils/column-key";
import type {
  ColumnSettings,
  DatasetColumn,
  RowValues,
} from "metabase-types/api";

import S from "./DetailsGroup.module.css";
import { Value } from "./Value";

interface Props {
  columns: DatasetColumn[];
  columnsSettings?: (ColumnSettings | undefined)[];
  responsive?: boolean;
  row: RowValues;
}

export const DetailsGroup = ({
  columns,
  columnsSettings,
  responsive,
  row,
}: Props) => {
  const tc = useTranslateContent();
  const occurrences = new Map<string, number>();

  return (
    <Stack data-testid="object-details" gap="xl">
      {columns.map((column, index) => {
        const value = getRowValue(columns, column, row);
        const columnSettings = columnsSettings?.[index] ?? {};
        const key = getColumnKey(column);
        const occurrence = occurrences.get(key) ?? 0;
        occurrences.set(key, occurrence + 1);

        return (
          <Group
            align="flex-start"
            data-testid="object-details-row"
            gap="xxl"
            key={`${key}:${occurrence}`}
            wrap="nowrap"
          >
            <Text
              c="text-secondary"
              className={S.name}
              data-testid="column-name"
              flex={responsive ? "0 1 50%" : "0 0 auto"}
              w={responsive ? undefined : rem(224)}
            >
              {getColumnTitle(column, columnSettings)}
            </Text>

            <Flex data-testid="value" flex={responsive ? "0 1 50%" : "1"}>
              <Value column={column} value={value}>
                {renderValue(tc, value, column, columnSettings)}
              </Value>
            </Flex>
          </Group>
        );
      })}
    </Stack>
  );
};
