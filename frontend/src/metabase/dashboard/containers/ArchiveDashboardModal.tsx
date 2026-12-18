import { useState } from "react";
import { t } from "ttag";
import _ from "underscore";

import { skipToken, useGetDashboardQuery } from "metabase/api";
import { ArchiveModal } from "metabase/common/components/ArchiveModal";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { LoadingSkeleton } from "metabase/common/components/Skeletons";
import { setArchivedDashboard } from "metabase/dashboard/actions";
import { getDashboardComplete } from "metabase/dashboard/selectors";
import { useDispatch, useSelector } from "metabase/redux";
import { useParams } from "metabase/router";
import { Skeleton } from "metabase/ui";
import * as Urls from "metabase/urls";
import type { Dashboard } from "metabase-types/api";

type OwnProps = {
  onClose: () => void;
};

type ArchiveDashboardModalProps = OwnProps & {
  /**
   * Until the dashboard loads, a skeleton stands in for the message and the
   * dashboard can't be moved to the trash yet.
   */
  dashboard: DashboardToArchive | undefined;
  onArchive: () => Promise<unknown>;
};

export const ArchiveDashboardModal = ({
  onClose,
  dashboard,
  onArchive,
}: ArchiveDashboardModalProps) => {
  const [loading, setLoading] = useState(false);

  const archive = async () => {
    setLoading(true);
    try {
      await onArchive();
    } finally {
      setLoading(false);
    }
  };

  return (
    <ArchiveModal
      title={t`Move this dashboard to trash?`}
      model="dashboard"
      modelId={dashboard ? Number(dashboard.id) : null}
      message={
        dashboard ? (
          getMessage(dashboard)
        ) : (
          <LoadingSkeleton py="xs">
            <Skeleton h={14} w="60%" radius="xs" />
          </LoadingSkeleton>
        )
      }
      onClose={onClose}
      isLoading={!dashboard || loading}
      onArchive={archive}
    />
  );
};

type DashboardToArchive = Pick<Dashboard, "id" | "dashcards">;

function getMessage(dashboard: DashboardToArchive) {
  const hasDashboardQuestions = dashboard.dashcards
    .filter((dc) => dc.card) // card might be null for virtual cards
    .some((dc) => _.isNumber(dc.card.dashboard_id));

  return hasDashboardQuestions
    ? t`This will trash the dashboard and the questions that are saved in it. Are you sure you want to do this?`
    : t`Are you sure you want to do this?`;
}

export const ArchiveDashboardModalConnectedInner = (props: OwnProps) => {
  const dispatch = useDispatch();
  const params = useParams();
  const id = Urls.extractCollectionId(params?.slug);
  // The modal opens over the dashboard, which has usually loaded already
  const openDashboard = useSelector(getDashboardComplete);
  const isOpenDashboard = id != null && openDashboard?.id === id;
  const { currentData: fetchedDashboard, error } = useGetDashboardQuery(
    id != null && !isOpenDashboard ? { id } : skipToken,
  );
  const dashboard = isOpenDashboard ? openDashboard : fetchedDashboard;

  if (error) {
    return <LoadingAndErrorWrapper error={error} />;
  }

  if (id == null) {
    return null;
  }

  // The modal opens at once and stays open while the dashboard loads, so its
  // button doesn't change under the pointer once it can be used
  return (
    <ArchiveDashboardModal
      dashboard={dashboard}
      onArchive={() => dispatch(setArchivedDashboard(true))}
      onClose={props.onClose}
    />
  );
};

export const ArchiveDashboardModalConnected =
  ArchiveDashboardModalConnectedInner;
