import { type CellAlign, HeaderCellWrapper } from "metabase/data-grid";
import { Text } from "metabase/ui";

type PreviewHeaderCellProps = {
  name: string;
  align?: CellAlign;
  className?: string;
};

export function PreviewHeaderCell({
  name,
  align,
  className,
}: PreviewHeaderCellProps) {
  return (
    <HeaderCellWrapper className={className} align={align}>
      <Text c="core-brand" fz="inherit" fw="inherit" lh="inherit" truncate>
        {name}
      </Text>
    </HeaderCellWrapper>
  );
}
