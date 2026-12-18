import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { getIsCurrentWorktreeReadOnly } from "metabase/common/remote-sync/selectors";
import { useSelector } from "metabase/redux";
import { useParams } from "metabase/router";
import { Center } from "metabase/ui";
import * as Urls from "metabase/urls";

import { TransformHeader } from "../../components/TransformHeader";
import {
  TransformPageSkeleton,
  TransformSettingsSkeleton,
} from "../../components/TransformSkeletons";
import { useTransformWithPolling } from "../../hooks/use-transform-with-polling";

import { TransformSettingsSection } from "./TransformSettingsSection";

type TransformSettingsPageParams = {
  transformId: string;
};

export const TransformSettingsPage = () => {
  const params = useParams<TransformSettingsPageParams>();
  const transformId = Urls.extractEntityId(params.transformId);
  const { transform, isLoading, error } = useTransformWithPolling(transformId);
  const remoteSyncReadOnly = useSelector(getIsCurrentWorktreeReadOnly);

  if (isLoading) {
    return (
      <TransformPageSkeleton>
        <TransformSettingsSkeleton />
      </TransformPageSkeleton>
    );
  }

  if (error || transform == null) {
    return (
      <Center h="100%">
        <LoadingAndErrorWrapper error={error} />
      </Center>
    );
  }

  return (
    <PageContainer data-testid="transforms-target-content">
      <TransformHeader transform={transform} />
      <TransformSettingsSection
        transform={transform}
        remoteSyncReadOnly={remoteSyncReadOnly}
      />
    </PageContainer>
  );
};
