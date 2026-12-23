/* eslint-disable @typescript-eslint/no-unsafe-argument, @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import type { FieldInputProps } from "formik";
import { useFormik } from "formik";
import { type JSX, useEffect } from "react";
import { t } from "ttag";

import { skipToken, useGetTableQuery } from "metabase/api";
import { FieldSet } from "metabase/common/components/FieldSet";
import { Link } from "metabase/common/components/Link";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import CS from "metabase/css/core/index.css";
import { useSelector, useStore } from "metabase/redux";
import type { State } from "metabase/redux/store";
import {
  SegmentEditor,
  getSegmentQuery,
  getSegmentQueryDefinition,
} from "metabase/segments";
import { Alert, Box, Button } from "metabase/ui";
import * as Lib from "metabase-lib";
import type { DatasetQuery, Segment, TableId } from "metabase-types/api";

import FormInput from "../FormInput";
import FormLabel from "../FormLabel";
import FormTextArea from "../FormTextArea";

import S from "./SegmentForm.module.css";

const SECTION_PADDING_X = { base: "md", sm: "1.75rem", md: "xxxl" };

export interface SegmentFormProps {
  segment?: Segment;
  onIsDirtyChange: (isDirty: boolean) => void;
  onSubmit: (values: Partial<Segment>) => void;
}

export const SegmentForm = ({
  segment,
  onIsDirtyChange,
  onSubmit,
}: SegmentFormProps): JSX.Element => {
  const isNew = segment == null;
  // `validate` runs outside render, on values this render has not seen, so it
  // reads the store at call time rather than closing over a selected value.
  const store = useStore();
  const isRemoteSyncReadOnly = useSelector(getIsCurrentWorktreeReadOnly);
  const { isValid, getFieldProps, getFieldMeta, handleSubmit, dirty } =
    useFormik({
      initialValues: segment ?? {},
      isInitialValid: false,
      validate: (values) => getFormErrors(values, store.getState()),
      onSubmit,
    });
  const definitionProps = getFieldProps("definition");
  const tableIdProps = getFieldProps("table_id");
  const nameMeta = getFieldMeta("name");
  const descriptionMeta = getFieldMeta("description");
  const revisionMessageMeta = getFieldMeta("revision_message");
  const editorQuery = useSelector((state) =>
    getSegmentQuery(state, definitionProps.value, tableIdProps.value),
  );
  const tableId = isNew ? tableIdProps.value : segment?.table_id;
  const { data: table } = useGetTableQuery(
    tableId ? { id: tableId } : skipToken,
  );
  // Treat a table that has not loaded as published, so the form stays
  // read-only until the answer is known.
  const isReadOnly =
    isRemoteSyncReadOnly &&
    tableId != null &&
    (table == null || table.collection != null);

  useEffect(() => {
    onIsDirtyChange(dirty);
  }, [dirty, onIsDirtyChange]);

  return (
    <Box component="form" className={S.form} onSubmit={handleSubmit}>
      <Box px={SECTION_PADDING_X} py="xxl">
        {isReadOnly && (
          <Alert
            size="compact"
            color="warning"
            display="inline-flex"
            mb="lg"
            title={t`This segment can't be edited because its table is published and synced content is read-only here.`}
            w="auto"
          />
        )}
        <FormLabel
          title={isNew ? t`Create Your Segment` : t`Edit Your Segment`}
          description={
            isNew
              ? t`Select and add filters to create your new segment.`
              : t`Make changes to your segment and leave an explanatory note.`
          }
        >
          <SegmentEditor
            {...getSegmentEditorProps(
              definitionProps,
              tableIdProps,
              editorQuery,
            )}
            isNew={isNew}
            readOnly={isReadOnly}
          />
        </FormLabel>
        <Box maw="36rem">
          <FormLabel
            htmlFor="name"
            title={t`Name Your Segment`}
            description={t`Give your segment a name to help others find it.`}
          >
            <FormInput
              {...getFieldProps("name")}
              touched={nameMeta.touched}
              error={nameMeta.error}
              id="name"
              placeholder={t`Something descriptive but not too long`}
              readOnly={isReadOnly}
            />
          </FormLabel>
          <FormLabel
            htmlFor="description"
            title={t`Describe Your Segment`}
            description={t`Give your segment a description to help others understand what it's about.`}
          >
            <FormTextArea
              {...getFieldProps("description")}
              touched={descriptionMeta.touched}
              error={descriptionMeta.error}
              id="description"
              placeholder={t`This is a good place to be more specific about less obvious segment rules`}
              readOnly={isReadOnly}
            />
          </FormLabel>
          {!isNew && !isReadOnly && (
            <FieldSet legend={t`Reason For Changes`} noPadding={false}>
              <FormLabel
                htmlFor="revision_message"
                description={t`Leave a note to explain what changes you made and why they were required.`}
              >
                <FormTextArea
                  {...getFieldProps("revision_message")}
                  touched={revisionMessageMeta.touched}
                  error={revisionMessageMeta.error}
                  id="revision_message"
                  placeholder={t`This will show up in the revision history for this segment to help everyone remember why things changed`}
                />
              </FormLabel>
              <SegmentFormActions isValid={isValid} />
            </FieldSet>
          )}
        </Box>
      </Box>
      {isNew && !isReadOnly && (
        <Box className={CS.borderTop} px={SECTION_PADDING_X} py="xxl">
          <SegmentFormActions isValid={isValid} />
        </Box>
      )}
    </Box>
  );
};

interface SegmentFormActionsProps {
  isValid: boolean;
}

const SegmentFormActions = ({
  isValid,
}: SegmentFormActionsProps): JSX.Element => {
  return (
    <div>
      <Button type="submit" variant="filled" disabled={!isValid} mr="lg">
        {t`Save changes`}
      </Button>
      <Button component={Link} to="/admin/datamodel/segments">
        {t`Cancel`}
      </Button>
    </div>
  );
};

const getFormErrors = (values: Partial<Segment>, state: State) => {
  const errors: Record<string, string> = {};

  if (!values.name) {
    errors.name = t`Name is required`;
  }

  if (!values.description) {
    errors.description = t`Description is required`;
  }

  if (values.id != null && !values.revision_message) {
    errors.revision_message = t`Revision message is required`;
  }

  const query = getSegmentQuery(state, values.definition, values.table_id);
  const filters = query ? Lib.filters(query, -1) : [];
  if (filters.length === 0) {
    errors.definition = t`At least one filter is required`;
  }

  return errors;
};

function getSegmentEditorProps(
  definitionProps: FieldInputProps<DatasetQuery | undefined>,
  tableIdProps: FieldInputProps<TableId | undefined>,
  query: Lib.Query | undefined,
) {
  return {
    query,
    onChange: (query: Lib.Query) => {
      definitionProps.onChange({
        target: {
          name: definitionProps.name,
          value: getSegmentQueryDefinition(query),
        },
      });
      tableIdProps.onChange({
        target: {
          name: tableIdProps.name,
          value: Lib.primarySourceTableId(query),
        },
      });
    },
  };
}
