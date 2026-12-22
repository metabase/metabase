import { type FormEvent, useState } from "react";
import { t } from "ttag";

import { useCreateSegmentMutation } from "metabase/api";
import { useMetadataToasts } from "metabase/common/hooks";
import { FilterPanel } from "metabase/querying/filters/components/FilterPanel";
import {
  Box,
  Button,
  Group,
  Modal,
  Stack,
  Text,
  TextInput,
  Textarea,
} from "metabase/ui";
import * as Lib from "metabase-lib";
import type { Segment } from "metabase-types/api";

interface SaveSegmentModalProps {
  /** The table with every filter that is on the page, the search included. */
  query: Lib.Query;
  onSave: (segment: Segment) => void;
  onClose: () => void;
}

/** Names the filters on the page, so they can be picked again as a segment. */
export function SaveSegmentModal({
  query: initialQuery,
  onSave,
  onClose,
}: SaveSegmentModalProps) {
  const [name, setName] = useState("");
  const [description, setDescription] = useState("");
  // The filters can still be changed or removed here, before they are saved.
  const [query, setQuery] = useState(initialQuery);
  const [createSegment, { isLoading: isSaving }] = useCreateSegmentMutation();
  const { sendSuccessToast, sendErrorToast } = useMetadataToasts();

  const hasFilters = Lib.filters(query, -1).length > 0;
  const isValid = name.trim().length > 0 && hasFilters;

  const handleSubmit = async (event: FormEvent) => {
    event.preventDefault();
    if (!isValid) {
      return;
    }
    const { data: segment, error } = await createSegment({
      name: name.trim(),
      definition: Lib.toJsQuery(query),
      description: description.trim() || undefined,
    });
    if (error || !segment) {
      sendErrorToast(t`Failed to create segment`);
    } else {
      sendSuccessToast(t`Segment created`);
      onSave(segment);
    }
  };

  return (
    <Modal
      opened
      title={t`Save this as a segment`}
      size="lg"
      onClose={onClose}
      data-testid="save-segment-modal"
    >
      <form onSubmit={handleSubmit}>
        <Stack gap="lg" mt="md">
          <TextInput
            label={t`Name`}
            placeholder={t`Something short and easy to recognize`}
            value={name}
            onChange={(event) => setName(event.target.value)}
            required
            data-autofocus
          />
          <Textarea
            label={t`Description`}
            placeholder={t`What this segment is for`}
            value={description}
            onChange={(event) => setDescription(event.target.value)}
            minRows={2}
            autosize
          />
          <Box>
            <Text fw="bold" mb="xs">{t`Filters`}</Text>
            {hasFilters ? (
              <FilterPanel query={query} onChange={setQuery} />
            ) : (
              <Text c="text-secondary">
                {t`A segment needs at least one filter.`}
              </Text>
            )}
          </Box>
          <Group justify="flex-end" gap="sm">
            <Button onClick={onClose}>{t`Cancel`}</Button>
            <Button
              type="submit"
              variant="filled"
              disabled={!isValid}
              loading={isSaving}
            >
              {t`Save`}
            </Button>
          </Group>
        </Stack>
      </form>
    </Modal>
  );
}
