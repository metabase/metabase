import cx from "classnames";
import { useFormik } from "formik";
import { useMemo, useState } from "react";
import { t } from "ttag";

import { EmptyState } from "metabase/common/components/EmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { modelIconMap } from "metabase/common/utils/icon";
import CS from "metabase/css/core/index.css";
import { connect } from "metabase/redux";
import R from "metabase/reference/Reference.module.css";
import { EditHeader } from "metabase/reference/components/EditHeader";
import EditableReferenceHeader from "metabase/reference/components/EditableReferenceHeader";
import Field from "metabase/reference/components/Field";
import F from "metabase/reference/components/Field.module.css";
import { List } from "metabase/reference/components/List";
import S from "metabase/reference/components/List/List.module.css";
import * as actions from "metabase/reference/reference";
import { updateField } from "metabase/reference/update-actions";
import * as Urls from "metabase/urls";
import { getIconForField } from "metabase-lib/v1/metadata/utils/fields";
import type {
  Field as ApiField,
  FieldId,
  IconName,
  Segment,
  Table,
  User,
} from "metabase-types/api";

import type { StateWithReference } from "../selectors";
import { getIsEditing, getUser } from "../selectors";
import type { FieldFormFieldsValues } from "../types";

type SegmentFieldListFormFields = Record<string, FieldFormFieldsValues>;

const emptyStateData = {
  get message() {
    return t`Fields in this table will appear here as they're added`;
  },
  icon: "fields" as const,
};

const mapStateToProps = (state: StateWithReference) => ({
  user: getUser(state),
  isEditing: getIsEditing(state),
});

const mapDispatchToProps = {
  updateField,
  ...actions,
  onSubmit: actions.rUpdateFields,
};

interface SegmentFieldListProps {
  segment: Segment | undefined;
  style: React.CSSProperties;
  isEditing?: boolean;
  startEditing: () => void;
  endEditing: () => void;
  user: User | null;
  table: Table | undefined;
  loading?: boolean;
  loadingError?: unknown;
  // The action handler in reference.ts types its own props parameter.
  onSubmit?: (
    entities: Record<string, ApiField>,
    fields: SegmentFieldListFormFields,
    props: any,
  ) => void;
}

const SegmentFieldList = (props: SegmentFieldListProps) => {
  const {
    segment,
    style,
    loadingError,
    loading,
    user,
    table,
    isEditing,
    startEditing,
    endEditing,
    onSubmit,
  } = props;

  const [saveError, setSaveError] = useState<unknown>(null);

  // `rUpdateFields` looks each edited field up by id.
  const entities = useMemo(
    () =>
      Object.fromEntries(
        (table?.fields ?? []).map((field) => [String(field.id), field]),
      ),
    [table],
  );

  const {
    isSubmitting,
    getFieldProps,
    getFieldMeta,
    handleSubmit,
    handleReset,
  } = useFormik<SegmentFieldListFormFields>({
    initialValues: {},
    onSubmit: async (fields): Promise<void> => {
      setSaveError(null);
      try {
        await onSubmit?.(entities, fields, {
          ...props,
          resetForm: handleReset,
        });
      } catch (error) {
        console.error(error);
        setSaveError(error);
      }
    },
  });

  const getFormField = (name: string) => ({
    ...getFieldProps(name),
    ...getFieldMeta(name),
  });

  const getNestedFormField = (id: string | number) => ({
    display_name: getFormField(`${id}.display_name`),
    description: getFormField(`${id}.description`),
    semantic_type: getFormField(`${id}.semantic_type`),
    fk_target_field_id: getFormField(`${id}.fk_target_field_id`),
    settings: getFormField(`${id}.settings`),
  });

  return (
    <form style={style} className={CS.full} onSubmit={handleSubmit}>
      {isEditing && (
        <EditHeader
          hasRevisionHistory={false}
          reinitializeForm={() => handleReset(undefined)}
          endEditing={endEditing}
          submitting={isSubmitting}
        />
      )}
      <EditableReferenceHeader
        type="segment"
        headerIcon={modelIconMap.segment}
        name={t`Fields in ${segment?.name}`}
        user={user}
        isEditing={isEditing}
        startEditing={startEditing}
      />
      <LoadingAndErrorWrapper
        loading={!loadingError && !saveError && (loading || isSubmitting)}
        error={saveError ?? loadingError}
      >
        {() =>
          table != null && Object.keys(entities).length > 0 ? (
            <div className={CS.wrapper}>
              <div
                className={cx(
                  CS.pl4,
                  CS.pb2,
                  CS.mb4,
                  CS.bgWhite,
                  CS.rounded,
                  CS.bordered,
                )}
              >
                <div className={S.item}>
                  <div className={R.columnHeader}>
                    <div className={cx(S.itemTitle, F.fieldNameTitle)}>
                      {t`Field name`}
                    </div>
                    <div className={cx(S.itemTitle, F.fieldType)}>
                      {t`Field type`}
                    </div>
                    <div className={cx(S.itemTitle, F.fieldDataType)}>
                      {t`Data type`}
                    </div>
                  </div>
                </div>
                <List>
                  {Object.values(entities).map(
                    (entity) =>
                      entity &&
                      entity.id &&
                      entity.name && (
                        <li className={CS.relative} key={String(entity.id)}>
                          <Field
                            databaseId={table.db_id}
                            field={entity}
                            url={
                              segment
                                ? Urls.referenceSegmentField(
                                    segment,
                                    // Unjustified type cast. FIXME
                                    entity.id as FieldId,
                                  )
                                : ""
                            }
                            // Unjustified type cast. FIXME
                            icon={getIconForField(entity) as IconName}
                            isEditing={isEditing}
                            // Unjustified type cast. FIXME
                            formField={getNestedFormField(entity.id as FieldId)}
                          />
                        </li>
                      ),
                  )}
                </List>
              </div>
            </div>
          ) : (
            <div className={S.empty}>
              <EmptyState {...emptyStateData} />
            </div>
          )
        }
      </LoadingAndErrorWrapper>
    </form>
  );
};

type SegmentFieldListOwnProps = Pick<
  SegmentFieldListProps,
  "segment" | "table" | "loading" | "loadingError"
>;

// eslint-disable-next-line import/no-default-export -- deprecated usage
export default connect(
  mapStateToProps,
  mapDispatchToProps,
)(
  // connect HOC tangle: the `metadataActions` / `actions` spreads in
  // `mapDispatchToProps` are untyped, so the dispatch props can't be matched
  // against the component's own props.
  SegmentFieldList as unknown as React.ComponentType<SegmentFieldListOwnProps>,
);
