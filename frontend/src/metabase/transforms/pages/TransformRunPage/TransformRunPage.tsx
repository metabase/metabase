import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { useParams } from "metabase/router";
import { useTransformWithPolling } from "metabase/transforms/hooks/use-transform-with-polling";
import { Center } from "metabase/ui";
import * as Urls from "metabase/urls";

import { TransformHeader } from "../../components/TransformHeader";
import {
  TransformPageSkeleton,
  TransformRunSectionSkeleton,
} from "../../components/TransformSkeletons";

import { RunSection } from "./RunSection";

type TransformRunPageParams = {
  transformId: string;
};

export const TransformRunPage = () => {
  const params = useParams<TransformRunPageParams>();
  const transformId = Urls.extractEntityId(params.transformId);
  const { transform, isLoading, error } = useTransformWithPolling(transformId);

  if (isLoading) {
    return (
      <TransformPageSkeleton>
        <TransformRunSectionSkeleton />
      </TransformPageSkeleton>
    );
  }

  if (error || !transform) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper error={error} />
      </Center>
    );
  }

  return (
    <PageContainer data-testid="transforms-run-content">
      <TransformHeader transform={transform} />
      <RunSection transform={transform} readOnly={!transform.can_write} />
    </PageContainer>
  );
};
