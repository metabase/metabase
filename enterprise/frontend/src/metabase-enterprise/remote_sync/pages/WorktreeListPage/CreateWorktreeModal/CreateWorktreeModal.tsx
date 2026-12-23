import { useField, useFormikContext } from "formik";
import { useId, useMemo, useState } from "react";
import { jt, t } from "ttag";
import _ from "underscore";
import * as Yup from "yup";

import { DelayedLoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper/DelayedLoadingAndErrorWrapper";
import { getIsReadWrite } from "metabase/common/remote-sync/selectors";
import {
  Form,
  FormCheckbox,
  FormErrorMessage,
  FormProvider,
  FormSelect,
  FormSubmitButton,
} from "metabase/forms";
import { useSelector } from "metabase/redux";
import {
  Box,
  Button,
  Code,
  FocusTrap,
  Group,
  Input,
  Modal,
  SelectItem,
  Stack,
  Text,
} from "metabase/ui";
import * as Errors from "metabase/utils/errors";
import { uuid } from "metabase/utils/uuid";
import {
  useCreateBranchMutation,
  useCreateWorktreeMutation,
  useGetRemoteSyncBranchesQuery,
} from "metabase-enterprise/api";
import type { RemoteSyncWorktree } from "metabase-types/api";

const SCHEMA_PREFIX = "mb__isolation__";
const SCHEMA_MAX_LENGTH = 63 - SCHEMA_PREFIX.length;

const getValidationSchema = () =>
  Yup.object({
    branch: Yup.string().required(Errors.required),
    use_isolation_schema: Yup.boolean().required(),
    isolation_schema: Yup.string()
      .default("")
      .when("use_isolation_schema", {
        is: true,
        then: (schema) =>
          schema
            .required(Errors.required)
            .max(SCHEMA_MAX_LENGTH, Errors.maxLength)
            .matches(/^\w+$/, {
              message: () =>
                t`must contain only letters, numbers and underscores`,
              excludeEmptyString: true,
            }),
      }),
  });

type CreateWorktreeValues = Yup.InferType<
  ReturnType<typeof getValidationSchema>
>;

const DROPDOWN_WIDTH = 314;

const getInitialValues = (): CreateWorktreeValues => ({
  branch: "",
  use_isolation_schema: false,
  isolation_schema: uuid().replaceAll("-", ""),
});

type CreateWorktreeModalProps = {
  opened: boolean;
  onCreate: (worktree: RemoteSyncWorktree) => void;
  onClose: () => void;
};

export function CreateWorktreeModal({
  opened,
  onCreate,
  onClose,
}: CreateWorktreeModalProps) {
  return (
    <Modal opened={opened} title={t`New worktree`} onClose={onClose}>
      <FocusTrap.InitialFocus />
      <CreateWorktreeModalBody onCreate={onCreate} onClose={onClose} />
    </Modal>
  );
}

type CreateWorktreeModalBodyProps = {
  onCreate: (worktree: RemoteSyncWorktree) => void;
  onClose: () => void;
};

function CreateWorktreeModalBody({
  onCreate,
  onClose,
}: CreateWorktreeModalBodyProps) {
  const { data, isLoading, error } = useGetRemoteSyncBranchesQuery();

  if (isLoading || error != null || data == null) {
    return <DelayedLoadingAndErrorWrapper loading={isLoading} error={error} />;
  }

  return (
    <CreateWorktreeForm
      branches={data.items}
      onCreate={onCreate}
      onClose={onClose}
    />
  );
}

type CreateWorktreeFormProps = {
  branches: string[];
  onCreate: (worktree: RemoteSyncWorktree) => void;
  onClose: () => void;
};

function CreateWorktreeForm({
  branches,
  onCreate,
  onClose,
}: CreateWorktreeFormProps) {
  const [createBranch] = useCreateBranchMutation();
  const [createWorktree] = useCreateWorktreeMutation();
  const validationSchema = useMemo(getValidationSchema, []);
  const [initialValues] = useState(getInitialValues);

  const handleSubmit = async (values: CreateWorktreeValues) => {
    const { branch, use_isolation_schema, isolation_schema } = values;
    if (!branches.includes(branch)) {
      await createBranch({ name: branch }).unwrap();
    }
    const worktree = await createWorktree({
      branch,
      use_isolation_schema,
      isolation_schema: use_isolation_schema
        ? `${SCHEMA_PREFIX}${isolation_schema}`
        : null,
    }).unwrap();
    onCreate(worktree);
  };

  return (
    <FormProvider
      initialValues={initialValues}
      validationSchema={validationSchema}
      onSubmit={handleSubmit}
    >
      <Form>
        <Stack gap="lg">
          <BranchSelect branches={branches} />
          <UseIsolationSchemaCheckbox />
          <IsolationSchemaInput />
          <Group>
            <Box flex={1}>
              <FormErrorMessage />
            </Box>
            <Button onClick={onClose}>{t`Cancel`}</Button>
            <FormSubmitButton label={t`Create worktree`} variant="filled" />
          </Group>
        </Stack>
      </Form>
    </FormProvider>
  );
}

type BranchSelectProps = {
  branches: string[];
};

function BranchSelect({ branches }: BranchSelectProps) {
  const canCreateBranch = useSelector(getIsReadWrite);
  const [{ value }] = useField<string>("branch");
  const [searchValue, setSearchValue] = useState(value);
  const newBranchName = searchValue.trim();
  const options = _.uniq([
    ...branches,
    ...(canCreateBranch && newBranchName !== "" ? [newBranchName] : []),
  ]);
  const isNewBranch = value !== "" && !branches.includes(value);

  return (
    <Stack gap="sm">
      <FormSelect
        name="branch"
        label={t`Branch`}
        placeholder={
          canCreateBranch ? t`Pick or type a branch` : t`Pick a branch`
        }
        data={options}
        searchable
        searchValue={searchValue}
        nothingFoundMessage={t`No branches found`}
        comboboxProps={{ width: DROPDOWN_WIDTH, position: "bottom-start" }}
        renderOption={({ option }) =>
          branches.includes(option.value) ? (
            <SelectItem>{option.value}</SelectItem>
          ) : (
            <NewBranchItem name={option.value} />
          )
        }
        onSearchChange={setSearchValue}
      />
      {isNewBranch && (
        <Text size="sm" c="text-secondary">
          {t`This branch will be created from the main branch.`}
        </Text>
      )}
    </Stack>
  );
}

function UseIsolationSchemaCheckbox() {
  return (
    <FormCheckbox
      name="use_isolation_schema"
      label={t`Allow transform runs`}
      description={t`Transforms write to a separate schema instead of your production tables. Queries in this worktree read from it automatically.`}
    />
  );
}

function IsolationSchemaInput() {
  const id = useId();
  const { values } = useFormikContext<CreateWorktreeValues>();
  const [field, { error, touched }] = useField<string>("isolation_schema");
  const visibleError = touched ? error : undefined;

  if (!values.use_isolation_schema) {
    return null;
  }

  return (
    <Input.Wrapper
      id={id}
      label={t`Schema`}
      description={t`The same schema name is used in every database where transforms run. If a database doesn’t have it, it’s created on the first run.`}
      error={visibleError}
      errorProps={{ role: "alert" }}
    >
      <Group align="flex-end" gap="sm" wrap="nowrap">
        <Code
          display="flex"
          h="2rem"
          px="sm"
          ff="inherit"
          fz="md"
          lh="1rem"
          style={{ alignItems: "center" }}
        >
          {SCHEMA_PREFIX}
        </Code>
        <Input {...field} id={id} error={visibleError != null} flex={1} />
      </Group>
    </Input.Wrapper>
  );
}

type NewBranchItemProps = {
  name: string;
};

function NewBranchItem({ name }: NewBranchItemProps) {
  return (
    <SelectItem>
      <Text c="inherit" lh="inherit">
        {jt`Create new branch ${<strong key="name">{name}</strong>}`}
      </Text>
    </SelectItem>
  );
}
