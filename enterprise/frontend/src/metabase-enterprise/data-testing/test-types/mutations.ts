import type { DataTestId, DataTestRequest } from "metabase-types/api";

import type {
  DataTest,
  DataTestCreateMutation,
  DataTestDeleteMutation,
  DataTestSubjectId,
  DataTestUpdateMutation,
  DataTestValues,
} from "../types";

type MutationHook<Arg, Result> = () => readonly [
  (arg: Arg) => PromiseLike<{ data?: Result; error?: unknown }>,
  { isLoading: boolean },
];

type DataTestMutationHooks<T extends DataTest, CreateRequest, UpdateRequest> = {
  useCreateMutation: MutationHook<CreateRequest, T>;
  useUpdateMutation: MutationHook<UpdateRequest, T>;
  useDeleteMutation: MutationHook<DataTestId, void>;
  getCreateRequest: (
    subjectId: DataTestSubjectId,
    values: DataTestValues,
  ) => CreateRequest;
  getUpdateRequest: (
    testId: DataTestId,
    values: DataTestValues,
  ) => UpdateRequest;
};

export function getDataTestRequest({
  name,
  description,
  inputs,
  expectations,
}: DataTestValues): DataTestRequest {
  return { name, description, inputs, expectations };
}

export function getDataTestRequestWithNow(values: DataTestValues) {
  return { ...getDataTestRequest(values), now: values.now ?? null };
}

export function getDataTestMutationHooks<
  T extends DataTest,
  CreateRequest,
  UpdateRequest,
>({
  useCreateMutation,
  useUpdateMutation,
  useDeleteMutation,
  getCreateRequest,
  getUpdateRequest,
}: DataTestMutationHooks<T, CreateRequest, UpdateRequest>) {
  function useCreateTestMutation(): DataTestCreateMutation<T> {
    const [createTest, { isLoading }] = useCreateMutation();
    return [
      (subjectId, values) => createTest(getCreateRequest(subjectId, values)),
      { isLoading },
    ];
  }

  function useUpdateTestMutation(): DataTestUpdateMutation<T> {
    const [updateTest, { isLoading }] = useUpdateMutation();
    return [
      (testId, values) => updateTest(getUpdateRequest(testId, values)),
      { isLoading },
    ];
  }

  function useDeleteTestMutation(): DataTestDeleteMutation {
    const [deleteTest, { isLoading }] = useDeleteMutation();
    return [deleteTest, { isLoading }];
  }

  return {
    useCreateTestMutation,
    useUpdateTestMutation,
    useDeleteTestMutation,
  };
}
