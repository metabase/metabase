import { useMemo } from "react";
import { t } from "ttag";
import _ from "underscore";
import * as Yup from "yup";

import {
  Form,
  FormErrorMessage,
  FormProvider,
  FormSelect,
  FormSubmitButton,
  FormTextInput,
  FormTextarea,
} from "metabase/forms";
import { Button, Modal, Stack } from "metabase/ui";
import * as Errors from "metabase/utils/errors";

import { QUALITY_CHECK_NAME_MAX_LENGTH } from "../constants";
import type {
  CreateQualityCheckRequest,
  QualityCheckSchedule,
  QualityCheckTable,
  QualityCheckType,
} from "../types";
import { getCheckTypeOptions, getScheduleOptions } from "../utils";

export type NewQualityCheck = Omit<CreateQualityCheckRequest, "owner">;

type CreateQualityCheckFormValues = {
  name: string;
  /** `Select` values are strings, so the table's id is kept as one */
  table_id: string | null;
  type: QualityCheckType;
  schedule: QualityCheckSchedule;
  description: string;
};

const INITIAL_VALUES: CreateQualityCheckFormValues = {
  name: "",
  table_id: null,
  type: "not_null",
  schedule: "daily",
  description: "",
};

const getValidationSchema = () =>
  Yup.object({
    name: Yup.string()
      .trim()
      .required(Errors.required)
      .max(QUALITY_CHECK_NAME_MAX_LENGTH, Errors.maxLength),
    table_id: Yup.string().nullable().required(Errors.required),
  });

type CreateQualityCheckModalProps = {
  tables: QualityCheckTable[];
  onCreate: (check: NewQualityCheck) => Promise<void>;
  onClose: () => void;
};

export function CreateQualityCheckModal({
  tables,
  onCreate,
  onClose,
}: CreateQualityCheckModalProps) {
  const tableOptions = useMemo(() => getTableOptions(tables), [tables]);

  const handleSubmit = async (values: CreateQualityCheckFormValues) => {
    const table = tables.find((table) => String(table.id) === values.table_id);
    if (table === undefined) {
      return;
    }
    await onCreate({
      name: values.name.trim(),
      table,
      type: values.type,
      schedule: values.schedule,
      description: values.description.trim() || null,
    });
    onClose();
  };

  return (
    <Modal
      title={t`Create a quality check`}
      opened
      onClose={onClose}
      density="relaxed"
      size="40rem"
    >
      <FormProvider
        initialValues={INITIAL_VALUES}
        validationSchema={getValidationSchema()}
        onSubmit={handleSubmit}
      >
        <Form>
          <Stack gap="xl">
            <FormTextInput
              name="name"
              label={t`Name`}
              placeholder={t`Orders have a customer`}
              maxLength={QUALITY_CHECK_NAME_MAX_LENGTH}
              required
            />
            <FormSelect
              name="table_id"
              label={t`Table`}
              data={tableOptions}
              nullable
              searchable
              required
            />
            <FormSelect
              name="type"
              label={t`Type`}
              data={getCheckTypeOptions()}
              required
            />
            <FormSelect
              name="schedule"
              label={t`Schedule`}
              data={getScheduleOptions()}
              required
            />
            <FormTextarea name="description" label={t`Description`} />
          </Stack>
          <Modal.Footer>
            <FormErrorMessage flex={1} />
            <Button onClick={onClose}>{t`Cancel`}</Button>
            <FormSubmitButton variant="filled" label={t`Create`} />
          </Modal.Footer>
        </Form>
      </FormProvider>
    </Modal>
  );
}

function getTableOptions(tables: QualityCheckTable[]) {
  const tablesBySchema = _.groupBy(
    tables,
    (table) => `${table.database_name} / ${table.schema}`,
  );
  return Object.entries(tablesBySchema).map(([group, schemaTables]) => ({
    group,
    items: schemaTables.map((table) => ({
      value: String(table.id),
      label: table.display_name,
    })),
  }));
}
