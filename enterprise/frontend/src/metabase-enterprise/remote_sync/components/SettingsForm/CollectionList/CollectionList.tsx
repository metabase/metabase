import { useField } from "formik";
import { t } from "ttag";

import { OFFICIAL_COLLECTION } from "metabase/common/collections/constants";
import { Badge, Group, Icon, Input, Stack, Switch, Text } from "metabase/ui";
import type {
  CollectionId,
  CollectionItem,
  RegularCollectionId,
} from "metabase-types/api";

type CollectionListProps = {
  title: string;
  description?: string;
  emptyMessage: string;
  collections: CollectionItem[];
  officialCollectionIds: ReadonlySet<CollectionId>;
};

export function CollectionList({
  title,
  description,
  emptyMessage,
  collections,
  officialCollectionIds,
}: CollectionListProps) {
  const [{ value }, , { setValue }] =
    useField<Record<RegularCollectionId, boolean>>("collectionIds");

  return (
    <Input.Wrapper label={title} description={description} labelElement="div">
      <Stack gap="sm">
        {collections.length === 0 && (
          <Text c="text-secondary">{emptyMessage}</Text>
        )}
        {collections.map((collection) => {
          const isChecked = value[collection.id] ?? false;
          const hasUnsyncedOfficialContent =
            !isChecked && officialCollectionIds.has(collection.id);

          return (
            <Group key={collection.id} gap="sm" wrap="nowrap">
              <Switch
                label={collection.name}
                checked={isChecked}
                onChange={(event) =>
                  setValue({
                    ...value,
                    [collection.id]: event.currentTarget.checked,
                  })
                }
              />
              {hasUnsyncedOfficialContent && (
                <Badge
                  size="sm"
                  variant="light"
                  leftSection={
                    <Icon
                      name={OFFICIAL_COLLECTION.icon}
                      c={OFFICIAL_COLLECTION.color}
                      size={12}
                    />
                  }
                >
                  {t`Official content`}
                </Badge>
              )}
            </Group>
          );
        })}
      </Stack>
    </Input.Wrapper>
  );
}
