import { useField } from "formik";

import { Input, Stack, Switch, Text } from "metabase/ui";
import type { RegularCollectionId } from "metabase-types/api";

import type { SyncableCollection } from "../../../types";

type CollectionListProps = {
  title: string;
  description?: string;
  emptyMessage: string;
  collections: SyncableCollection[];
};

export function CollectionList({
  title,
  description,
  emptyMessage,
  collections,
}: CollectionListProps) {
  const [{ value }, , { setValue }] =
    useField<Record<RegularCollectionId, boolean>>("collections");

  return (
    <Input.Wrapper label={title} description={description} labelElement="div">
      <Stack gap="sm">
        {collections.length === 0 && (
          <Text c="text-secondary">{emptyMessage}</Text>
        )}
        {collections.map((collection) => (
          <Switch
            key={collection.id}
            label={collection.name}
            checked={value[collection.id] ?? false}
            onChange={(event) =>
              setValue({
                ...value,
                [collection.id]: event.currentTarget.checked,
              })
            }
          />
        ))}
      </Stack>
    </Input.Wrapper>
  );
}
