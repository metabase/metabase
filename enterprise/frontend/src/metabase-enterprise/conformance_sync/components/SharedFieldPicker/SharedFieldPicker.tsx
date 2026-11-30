import { useMemo } from "react";
import { msgid, ngettext, t } from "ttag";

import { Select, type SelectProps } from "metabase/ui";

interface Props extends Omit<SelectProps, "data" | "value" | "onChange"> {
  value: boolean;
  /** The number of tables that hold a copy of the field. */
  tableCount: number;
  onChange: (value: boolean) => void;
}

/**
 * Picks whether a field of a table that repeats in each schema is a Shared Field: one type, one formatting and one
 * list of values for all the tables, or a field with values of its own in each table.
 */
export const SharedFieldPicker = ({
  comboboxProps,
  value,
  tableCount,
  onChange,
  ...props
}: Props) => {
  const data = useMemo(() => getData(tableCount), [tableCount]);

  const handleChange = (value: string) => {
    onChange(value === "true");
  };

  return (
    <Select
      comboboxProps={{
        middlewares: {
          flip: true,
          size: {
            padding: 6,
          },
        },
        position: "bottom-start",
        ...comboboxProps,
      }}
      data={data}
      placeholder={t`Select where the values come from`}
      value={String(value)}
      onChange={handleChange}
      {...props}
    />
  );
};

function getData(tableCount: number) {
  return [
    {
      label: ngettext(
        msgid`Shared across ${tableCount} shard`,
        `Shared across ${tableCount} shards`,
        tableCount,
      ),
      value: "true",
    },
    { label: t`Per shard`, value: "false" },
  ];
}
