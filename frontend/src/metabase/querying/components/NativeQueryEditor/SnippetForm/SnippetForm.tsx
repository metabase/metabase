import { useMemo } from "react";
import { t } from "ttag";
import * as Yup from "yup";

import { useListCollectionsQuery } from "metabase/api";
import FormCollectionPicker from "metabase/common/collections/containers/FormCollectionPicker";
import { FormFooter } from "metabase/common/components/FormFooter";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormSubmitButton,
  FormTextInput,
  FormTextarea,
} from "metabase/forms";
import { Button, Icon, Stack } from "metabase/ui";
import * as Errors from "metabase/utils/errors";
import type { Collection, NativeQuerySnippet } from "metabase-types/api";

import S from "./SnippetForm.module.css";

const SNIPPET_SCHEMA = Yup.object({
  name: Yup.string()
    .required(Errors.required)
    .max(100, Errors.maxLength)
    .default(""),
  description: Yup.string().nullable().max(500, Errors.maxLength).default(null),
  content: Yup.string()
    .required(Errors.required)
    .max(10000, Errors.maxLength)
    .default(""),
  collection_id: Yup.number().nullable().default(null),
});

export type SnippetFormValues = Pick<
  NativeQuerySnippet,
  "name" | "description" | "content" | "collection_id"
>;

export interface SnippetFormOwnProps {
  snippet?: Partial<SnippetFormValues>;
  isEditing: boolean;
  isDirty?: boolean;
  onSubmit: (snippet: SnippetFormValues) => void | Promise<void>;
  onArchive?: () => void | Promise<void>;
  onCancel?: () => void;
}

interface SnippetLoaderProps {
  snippetCollections: Collection[];
}
type SnippetFormProps = SnippetFormOwnProps & SnippetLoaderProps;

function SnippetFormInner({
  snippet,
  snippetCollections,
  isEditing,
  isDirty: isInitiallyDirty = false,
  onSubmit,
  onArchive,
  onCancel,
}: SnippetFormProps) {
  const hasManyCollections = snippetCollections.length > 1;

  const initialValues = useMemo(
    () =>
      SNIPPET_SCHEMA.cast(
        {
          ...snippet,
          content: snippet?.content || "",
        },
        { stripUnknown: true },
      ),
    [snippet],
  );

  return (
    <FormProvider
      initialValues={initialValues}
      validationSchema={SNIPPET_SCHEMA}
      onSubmit={onSubmit}
    >
      {({ dirty }) => (
        <Form disabled={!dirty && !isInitiallyDirty} className={S.SnippetForm}>
          <Stack gap="xl">
            <FormTextarea
              classNames={{ input: S.FormSnippetTextArea }}
              name="content"
              label={t`Enter some SQL here so you can reuse it later`}
              placeholder="AND canceled_at IS null\nAND account_type = 'PAID'"
              autosize={false}
              resize="vertical"
              rows={5}
            />
            <FormTextInput
              name="name"
              label={t`Give your snippet a name`}
              placeholder={t`Current Customers`}
            />
            <FormTextarea
              name="description"
              label={t`Add a description`}
              placeholder={t`It's optional but oh, so helpful`}
              autosize
              minRows={1}
              maxRows={6}
              nullable
            />
            {hasManyCollections && (
              <FormCollectionPicker
                name="collection_id"
                title={t`Folder this should be in`}
                collectionPickerModalProps={{ namespaces: ["snippets"] }}
              />
            )}
          </Stack>
          <FormFooter>
            {isEditing && (
              <Button
                type="button"
                className={S.ArchiveButton}
                leftSection={<Icon name="archive" />}
                variant="transparent"
                size="compact-md"
                me="auto"
                onClick={onArchive}
              >
                {t`Archive`}
              </Button>
            )}
            <FormErrorMessage inline flex={1} />
            {!!onCancel && (
              <Button type="button" onClick={onCancel}>
                {t`Cancel`}
              </Button>
            )}
            <FormSubmitButton
              label={t`Save`}
              disabled={!dirty && !isInitiallyDirty}
              variant="filled"
            />
          </FormFooter>
        </Form>
      )}
    </FormProvider>
  );
}

export function SnippetForm(props: SnippetFormOwnProps) {
  const {
    data: snippetCollections,
    isLoading,
    error,
  } = useListCollectionsQuery({ namespace: "snippets" });
  return (
    <LoadingAndErrorWrapper loading={isLoading} error={error} noWrapper>
      <SnippetFormInner
        {...props}
        snippetCollections={snippetCollections ?? []}
      />
    </LoadingAndErrorWrapper>
  );
}
