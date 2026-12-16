import { useDidUpdate } from "@mantine/hooks";

import { useInitialCollectionId } from "metabase/common/collections/hooks";
import { useDispatch } from "metabase/redux";
import { closeNavbar } from "metabase/redux/app";
import { useLocation, useNavigate, useParams } from "metabase/router";
import * as Urls from "metabase/urls";
import type { CollectionId, Dashboard } from "metabase-types/api";

import { CreateDashboardModal } from "./CreateDashboardModal";

type NewDashboardModalProps = {
  collectionId?: CollectionId;
  onClose: () => void;
};

export function NewDashboardModal({
  collectionId,
  onClose,
}: NewDashboardModalProps) {
  const location = useLocation();
  const params = useParams();
  const navigate = useNavigate();
  const dispatch = useDispatch();
  const initialCollectionId = useInitialCollectionId({
    collectionId,
    location,
    params,
  });

  useDidUpdate(onClose, [location.pathname]);

  const handleCreate = (dashboard: Dashboard) => {
    onClose();
    dispatch(closeNavbar());
    navigate(Urls.dashboard(dashboard, { editMode: true }));
  };

  return (
    <CreateDashboardModal
      collectionId={initialCollectionId}
      opened
      onCreate={handleCreate}
      onClose={onClose}
    />
  );
}
