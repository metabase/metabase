import type { ReactNode } from "react";

import { Input, Stack } from "metabase/ui";

type CollectionListProps = {
  title: string;
  children: ReactNode;
};

export function CollectionList({ title, children }: CollectionListProps) {
  return (
    <Input.Wrapper label={title} labelElement="div">
      <Stack gap="sm">{children}</Stack>
    </Input.Wrapper>
  );
}
