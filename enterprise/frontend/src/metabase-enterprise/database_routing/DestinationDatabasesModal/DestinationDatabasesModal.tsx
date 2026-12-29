import { t } from "ttag";

import { useListDatabasesQuery } from "metabase/api";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useNavigate, useParams } from "metabase/router";
import { Modal } from "metabase/ui";
import * as Urls from "metabase/urls";

import { DestinationDatabasesList } from "../DestinationDatabasesList";

import S from "./DestinationDatabasesModal.module.css";

export const DestinationDatabasesModal = () => {
  const params = useParams<{ databaseId: string }>();
  const primaryDbId = parseInt(params.databaseId ?? "", 10);

  const { data, isLoading, error } = useListDatabasesQuery({
    router_database_id: primaryDbId,
  });

  const navigate = useNavigate();
  const handleCloseModal = () => {
    navigate(Urls.viewDatabase(primaryDbId));
  };

  return (
    <Modal
      opened
      title={t`Destination databases`}
      onClose={handleCloseModal}
      classNames={{
        content: S.modalRoot,
        header: S.modalHeader,
        body: S.modalBody,
      }}
    >
      <LoadingAndErrorWrapper loading={isLoading} error={error}>
        <DestinationDatabasesList
          primaryDatabaseId={primaryDbId}
          destinationDatabases={data?.data ?? []}
        />
      </LoadingAndErrorWrapper>
    </Modal>
  );
};
