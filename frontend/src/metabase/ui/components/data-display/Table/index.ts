import { Table } from "@mantine/core";

export { Table };
export type {
  TableCaptionProps,
  TableData,
  TableProps,
  TableScrollContainerProps,
  TableTbodyProps,
  TableTdProps,
  TableTfootProps,
  TableThProps,
  TableTheadProps,
  TableTrProps,
} from "@mantine/core";

export const tableOverrides = {
  Table: Table.extend({
    defaultProps: {
      borderColor: "border-neutral",
      highlightOnHoverColor: "background_surface-hover",
    },
  }),
};
