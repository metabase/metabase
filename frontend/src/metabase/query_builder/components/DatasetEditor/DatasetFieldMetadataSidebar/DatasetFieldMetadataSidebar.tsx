import {
  type ChangeEvent,
  type KeyboardEventHandler,
  memo,
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
} from "react";
import { t } from "ttag";
import _ from "underscore";

import { SidebarContent } from "metabase/common/components/SidebarContent";
import { FIELD_VISIBILITY_TYPES } from "metabase/common/utils/fields";
import {
  Form,
  FormProvider,
  FormRadioGroup,
  FormSwitch,
  FormTextInput,
  FormTextarea,
} from "metabase/forms";
import { useSelector } from "metabase/redux";
import { Alert, Box, Icon, Input, Radio, Stack, Tabs } from "metabase/ui";
import { color } from "metabase/ui/colors";
import { formatNumber } from "metabase/utils/formatting";
import {
  ColumnSettings,
  type ColumnSettingsProps,
  hasColumnSettingsWidgets,
} from "metabase/visualizations/components/ColumnSettings";
import { getGlobalSettingsForColumn } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import { isCurrency, isFK } from "metabase-lib/v1/types/utils/isa";
import type {
  ColumnSettings as ColumnSettingsType,
  DatasetColumn,
  Field,
  FieldId,
  FieldVisibilityType,
} from "metabase-types/api";
import type { ModelIndex } from "metabase-types/api/modelIndexes";

import type { FieldWithMaybeIndex } from "../../../model-indexes/actions";
import { canIndexField } from "../../../model-indexes/utils";
import { getOriginalModelColumn } from "../../../store/selectors";
import { isPropertyOverridden } from "../../../utils";
import { EDITOR_TAB_INDEXES } from "../constants";

import { DatasetFieldMetadataCurrencyPicker } from "./DatasetFieldMetadataCurrencyPicker";
import { DatasetFieldMetadataFkTargetPicker } from "./DatasetFieldMetadataFkTargetPicker";
import { DatasetFieldMetadataSemanticTypePicker } from "./DatasetFieldMetadataSemanticTypePicker";
import DatasetFieldMetadataSidebarS from "./DatasetFieldMetadataSidebar.module.css";
import { MappedFieldPicker } from "./MappedFieldPicker";
import { useShouldIndex } from "./use-should-index";

type VisibilityType = (typeof FIELD_VISIBILITY_TYPES)[number];

type FieldMetadataFormValues = {
  display_name: Field["display_name"];
  description: Field["description"];
  semantic_type: Field["semantic_type"];
  fk_target_field_id: Field["fk_target_field_id"];
  visibility_type: Field["visibility_type"];
  should_index: boolean;
  settings: Field["settings"];
  id?: Field["id"];
};

type InheritableProperty =
  | "display_name"
  | "description"
  | "semantic_type"
  | "fk_target_field_id";

type DatasetFieldMetadataSidebarProps = {
  dataset: Question;
  field: FieldWithMaybeIndex;
  isLastField: boolean;
  handleFirstFieldFocus: () => void;
  onFieldMetadataChange: (values: Partial<DatasetColumn>) => void;
  onMappedDatabaseColumnChange: (value: FieldId | null) => void;
  modelIndexes?: ModelIndex[];
};

function getVisibilityTypeName(visibilityType: VisibilityType) {
  if (visibilityType.id === "normal") {
    return t`Table and details views`;
  }
  if (visibilityType.id === "details-only") {
    return t`Detail views only`;
  }
  return visibilityType.name;
}

const getVisibilityTypeOptions = () =>
  FIELD_VISIBILITY_TYPES.filter((type) => type.id !== "sensitive").map(
    (type) => ({
      name: getVisibilityTypeName(type),
      value: type.id,
    }),
  );

const VIEW_AS_FIELDS = ["view_as", "link_text", "link_url"];

const MAX_INDEXED_RECORDS = 25000;

const HIDDEN_COLUMN_FORMATTING_OPTIONS = new Set([
  "column_title",
  ...VIEW_AS_FIELDS,
]);

const VIEW_AS_RELATED_FORMATTING_OPTIONS = new Set(VIEW_AS_FIELDS);

const TAB = {
  SETTINGS: "settings",
  FORMATTING: "formatting",
} as const;

const DEBOUNCE_MS = 500;

type DatasetFieldTab = (typeof TAB)[keyof typeof TAB];

const TAB_OPTIONS = [
  {
    get name() {
      return t`Settings`;
    },
    value: TAB.SETTINGS,
  },
  {
    get name() {
      return t`Formatting`;
    },
    value: TAB.FORMATTING,
  },
];

function ClearFieldButton({ onClick }: { onClick: () => void }) {
  return (
    <Input.ClearButton
      aria-label={t`Clear`}
      c="text-primary"
      tabIndex={-1}
      onClick={onClick}
    />
  );
}

function DatasetFieldMetadataSidebarInner({
  dataset,
  field,
  isLastField,
  handleFirstFieldFocus,
  onFieldMetadataChange,
  onMappedDatabaseColumnChange,
  modelIndexes,
}: DatasetFieldMetadataSidebarProps) {
  const displayNameInputRef = useRef<HTMLInputElement>(null);
  const originalField = useSelector((state) =>
    getOriginalModelColumn(state, field.name),
  );

  const canIndex = dataset.isSaved() && canIndexField(field, dataset);
  const { isNative } = Lib.queryDisplayInfo(dataset.query());
  const { shouldIndex, setShouldIndex } = useShouldIndex({
    field,
    modelIndexes,
  });

  const initialValues = useMemo(() => {
    const { overridden_properties } = field;
    const isOverridden = (property: InheritableProperty) =>
      isPropertyOverridden({ overridden_properties }, property);
    // what the user did not override is a placeholder and not a value
    const values: FieldMetadataFormValues = {
      display_name: isOverridden("display_name") ? field.display_name : "",
      description: isOverridden("description")
        ? (field.description ?? null)
        : null,
      semantic_type: isOverridden("semantic_type")
        ? (field.semantic_type ?? null)
        : null,
      fk_target_field_id: isOverridden("fk_target_field_id")
        ? field.fk_target_field_id || null
        : null,
      visibility_type: field.visibility_type || "normal",
      should_index: shouldIndex,
      settings: field.settings,
    };

    if (isNative) {
      values.id = field.id;
    }
    return values;
  }, [field, isNative, shouldIndex]);

  const [tab, setTab] = useState<DatasetFieldTab>(TAB.SETTINGS);

  const handleFormattingSettingsChange = useCallback(
    (settings: ColumnSettingsType) => {
      onFieldMetadataChange({ settings });
    },
    [onFieldMetadataChange],
  );

  const columnSettingsProps = useMemo<ColumnSettingsProps>(
    () => ({
      column: field,
      value: field.settings,
      onChangeSetting: handleFormattingSettingsChange,
      inheritedSettings: getGlobalSettingsForColumn(),
      variant: "form-field",
    }),
    [field, handleFormattingSettingsChange],
  );

  const hasColumnFormattingOptions = useMemo<boolean>(
    () =>
      hasColumnSettingsWidgets({
        ...columnSettingsProps,
        denylist: HIDDEN_COLUMN_FORMATTING_OPTIONS,
      }),
    [columnSettingsProps],
  );

  useEffect(() => {
    if (!hasColumnFormattingOptions && tab !== TAB.SETTINGS) {
      setTab(TAB.SETTINGS);
    }
  }, [tab, hasColumnFormattingOptions]);

  const onLastEssentialFieldKeyDown: KeyboardEventHandler<HTMLInputElement> =
    useCallback(
      (e) => {
        const isNextFieldAction = !e.shiftKey && e.key === "Tab";
        if (isNextFieldAction && isLastField) {
          e.preventDefault();
          handleFirstFieldFocus();
        }
      },
      [isLastField, handleFirstFieldFocus],
    );

  const changeDisplayNameDebounced = useMemo(
    () =>
      _.debounce(
        (display_name: string) => onFieldMetadataChange({ display_name }),
        DEBOUNCE_MS,
      ),
    [onFieldMetadataChange],
  );

  const changeDescriptionDebounced = useMemo(
    () =>
      _.debounce(
        (description: string) => onFieldMetadataChange({ description }),
        DEBOUNCE_MS,
      ),
    [onFieldMetadataChange],
  );

  const handleDisplayNameChange = useCallback(
    (e: ChangeEvent<HTMLInputElement>) =>
      changeDisplayNameDebounced(e.target.value),
    [changeDisplayNameDebounced],
  );

  const handleDisplayNameClear = useCallback(() => {
    changeDisplayNameDebounced.cancel();
    onFieldMetadataChange({ display_name: "" });
  }, [changeDisplayNameDebounced, onFieldMetadataChange]);

  const handleDescriptionChange = useCallback(
    (e: ChangeEvent<HTMLTextAreaElement>) =>
      changeDescriptionDebounced(e.target.value),
    [changeDescriptionDebounced],
  );

  const handleDescriptionClear = useCallback(() => {
    changeDescriptionDebounced.cancel();
    onFieldMetadataChange({ description: "" });
  }, [changeDescriptionDebounced, onFieldMetadataChange]);

  const handleSemanticTypeChange = useCallback(
    (value: string | null) =>
      onFieldMetadataChange({
        semantic_type: value,
      }),
    [onFieldMetadataChange],
  );

  const handleFkTargetChange = useCallback(
    (value: FieldId | null) =>
      onFieldMetadataChange({
        fk_target_field_id: value,
      }),
    [onFieldMetadataChange],
  );

  const handleVisibilityTypeChange = useCallback(
    (value: string) =>
      onFieldMetadataChange({
        // the radio options are built from FIELD_VISIBILITY_TYPES ids
        visibility_type: value as FieldVisibilityType,
      }),
    [onFieldMetadataChange],
  );

  const handleShouldIndexChange = useCallback(
    (e: ChangeEvent<HTMLInputElement>) => {
      setShouldIndex(e.target.checked);
      onFieldMetadataChange({
        should_index: e.target.checked,
      });
    },
    [onFieldMetadataChange, setShouldIndex],
  );

  return (
    <SidebarContent>
      <FormProvider<FieldMetadataFormValues>
        initialValues={initialValues}
        enableReinitialize
        onSubmit={_.noop}
      >
        {({ values: formFieldValues, setFieldValue }) => {
          return (
            <Form>
              <div className={DatasetFieldMetadataSidebarS.MainFormContainer}>
                <FormTextInput
                  name="display_name"
                  onChange={handleDisplayNameChange}
                  label={t`Display name`}
                  placeholder={originalField?.display_name ?? field.name}
                  rightSection={
                    formFieldValues.display_name && (
                      <ClearFieldButton
                        onClick={() => {
                          setFieldValue("display_name", "");
                          handleDisplayNameClear();
                        }}
                      />
                    )
                  }
                  rightSectionPointerEvents="all"
                  tabIndex={EDITOR_TAB_INDEXES.ESSENTIAL_FORM_FIELD}
                  ref={displayNameInputRef}
                  mb="1.5rem"
                  styles={{
                    wrapper: {
                      position: "relative",
                      "&::before": {
                        content: `"${field.name}"`,
                        position: "absolute",
                        left: "0.75rem",
                        top: "0.5rem",
                        fontSize: "0.625rem",
                        color: color("text-secondary"),
                        whiteSpace: "nowrap",
                        overflow: "hidden",
                        textOverflow: "ellipsis",
                        maxWidth: "90%",
                      },
                    },
                  }}
                />
                <FormTextarea
                  name="description"
                  label={t`Description`}
                  placeholder={originalField?.description ?? undefined}
                  rightSection={
                    formFieldValues.description && (
                      <ClearFieldButton
                        onClick={() => {
                          setFieldValue("description", "");
                          handleDescriptionClear();
                        }}
                      />
                    )
                  }
                  rightSectionPointerEvents="all"
                  tabIndex={EDITOR_TAB_INDEXES.ESSENTIAL_FORM_FIELD}
                  mb="1.5rem"
                  onChange={handleDescriptionChange}
                />
                {isNative && (
                  <Box mb="1.5rem">
                    <MappedFieldPicker
                      name="id"
                      label={t`Database column this maps to`}
                      tabIndex={EDITOR_TAB_INDEXES.ESSENTIAL_FORM_FIELD}
                      databaseId={dataset.databaseId()}
                      onChange={onMappedDatabaseColumnChange}
                    />
                  </Box>
                )}
                <Stack gap="sm" mb="1.5rem">
                  <DatasetFieldMetadataSemanticTypePicker
                    field={field}
                    originalField={originalField}
                    tabIndex={EDITOR_TAB_INDEXES.ESSENTIAL_FORM_FIELD}
                    onChange={handleSemanticTypeChange}
                    onKeyDown={onLastEssentialFieldKeyDown}
                  />
                  {isCurrency(field) && (
                    <DatasetFieldMetadataCurrencyPicker
                      onChange={handleFormattingSettingsChange}
                    />
                  )}
                  {isFK(field) && (
                    <DatasetFieldMetadataFkTargetPicker
                      // a model always maps to a concrete database
                      databaseId={dataset.databaseId()!}
                      field={field}
                      originalField={originalField}
                      onChange={handleFkTargetChange}
                    />
                  )}
                </Stack>
              </div>

              <Tabs value={tab} onChange={(value) => value && setTab(value)}>
                {hasColumnFormattingOptions ? (
                  <Tabs.List px="1rem">
                    {TAB_OPTIONS.map((option) => (
                      <Tabs.Tab
                        value={option.value}
                        key={`tab-${option.value}`}
                      >
                        {option.name}
                      </Tabs.Tab>
                    ))}
                  </Tabs.List>
                ) : (
                  <Box className={DatasetFieldMetadataSidebarS.Divider} />
                )}
                <Tabs.Panel value={TAB.SETTINGS} px="1.5rem" pt="1.5rem">
                  <Box mb="1.5rem">
                    <FormRadioGroup
                      name="visibility_type"
                      label={t`This column should appear in…`}
                      // These are pulled from the form-field variant in ChartSettingsWidget.tsx
                      labelProps={{
                        fz: "0.75rem",
                        lh: "0.875rem",
                      }}
                      onChange={handleVisibilityTypeChange}
                    >
                      {getVisibilityTypeOptions().map((option) => (
                        <Radio
                          key={`visibility-type-${option.value}`}
                          value={option.value}
                          label={option.name}
                          mb="0.5rem"
                          fw="bold"
                          styles={{
                            label: {
                              fontSize: "0.875rem",
                            },
                          }}
                        />
                      ))}
                    </FormRadioGroup>
                  </Box>
                  <Box fw="bold">
                    <ColumnSettings
                      {...columnSettingsProps}
                      allowlist={VIEW_AS_RELATED_FORMATTING_OPTIONS}
                    />
                  </Box>
                </Tabs.Panel>
                <Tabs.Panel value={TAB.FORMATTING} px="1.5rem" pt="1.5rem">
                  <ColumnSettings
                    {...columnSettingsProps}
                    denylist={HIDDEN_COLUMN_FORMATTING_OPTIONS}
                  />
                </Tabs.Panel>
              </Tabs>

              {canIndex && (
                <Stack gap="md" mx="1.5rem" maw="300px">
                  <FormSwitch
                    name="should_index"
                    label={t`Surface individual records in search by matching against this column`}
                    fw="bold"
                    onChange={handleShouldIndexChange}
                    labelPosition="left"
                    classNames={{
                      label: DatasetFieldMetadataSidebarS.IndexSwitchLabel,
                    }}
                  />
                  <Alert
                    size="compact"
                    variant="light"
                    icon={<Icon name="info" />}
                    data-testid="model-index-alert"
                  >
                    {t`Record search covers at most ${formatNumber(MAX_INDEXED_RECORDS)} records of a model. To find any record, use a question with a dropdown filter: pick a value from the list to see its record.`}
                  </Alert>
                </Stack>
              )}
            </Form>
          );
        }}
      </FormProvider>
    </SidebarContent>
  );
}

export const DatasetFieldMetadataSidebar = memo(
  DatasetFieldMetadataSidebarInner,
);
