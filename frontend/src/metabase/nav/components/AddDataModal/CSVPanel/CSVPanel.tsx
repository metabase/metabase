import type { ReactNode } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import {
  StoragePurchaseButton,
  StorageSetupErrorView,
  StorageSetupView,
} from "metabase/common/components/upsells/StoragePurchaseModal";
import { Box, Button, Group } from "metabase/ui";
import * as Urls from "metabase/urls";

import { ADD_DATA_INNER_WIDTH } from "../../../constants";
import { getStorageNotProvisionedSubtitle } from "../../../utils";
import { AddDataLoadingState } from "../../AddDataLoadingState";
import { ContactAdminAlert } from "../../ContactAdminAlert";
import { AddDataEmptyState } from "../AddDataEmptyState";

import { CSVUpload } from "./CSVUpload";
import { useCsvPanelState } from "./hooks";
import IconCSV from "./illustrations/csv.svg?component";

type CSVPanelProps = {
  onClose: () => void;
};

export function CSVPanel({ onClose }: CSVPanelProps) {
  const state = useCsvPanelState();

  return match(state)
    .with({ type: "loading" }, () => <AddDataLoadingState />)
    .with({ type: "provisioning-storage" }, () => <StorageSetupView />)
    .with({ type: "storage-setup-failed" }, () => <StorageSetupErrorView />)
    .with({ type: "storage-not-provisioned" }, () => (
      <CSVEmptyState subtitle={getStorageNotProvisionedSubtitle()} />
    ))
    .with({ type: "ask-admin" }, () => (
      <CSVEmptyState
        subtitle={t`Work with CSVs, just like with any other data source.`}
      >
        <ContactAdminAlert reason="enable-csv-upload" />
      </CSVEmptyState>
    ))
    .with({ type: "no-upload-permission" }, () => (
      <CSVEmptyState
        subtitle={t`Work with CSVs, just like with any other data source.`}
      >
        <ContactAdminAlert reason="obtain-csv-upload-permission" />
      </CSVEmptyState>
    ))
    .with({ type: "needs-uploads-setup" }, ({ canOfferStorage }) => (
      <EnableUploadsEmptyState canOfferStorage={canOfferStorage} />
    ))
    .with({ type: "ready" }, () => <CSVUpload onClose={onClose} />)
    .exhaustive();
}

type CSVEmptyStateProps = {
  subtitle: string;
  children?: ReactNode;
};

function CSVEmptyState({ subtitle, children }: CSVEmptyStateProps) {
  return (
    <AddDataEmptyState
      title={t`Upload CSV files`}
      subtitle={subtitle}
      illustration={<Box component={IconCSV} c="core-brand" h={48} />}
    >
      {children}
    </AddDataEmptyState>
  );
}

type EnableUploadsEmptyStateProps = {
  canOfferStorage: boolean;
};

function EnableUploadsEmptyState({
  canOfferStorage,
}: EnableUploadsEmptyStateProps) {
  return (
    <CSVEmptyState
      subtitle={
        canOfferStorage
          ? // eslint-disable-next-line metabase/no-literal-metabase-strings -- Upsell for Metabase Storage, only visible to admins
            t`To work with CSVs, either enable file uploads in your database, or add Metabase Storage.`
          : t`To work with CSVs, enable file uploads in your database.`
      }
    >
      <Group gap="sm" justify="center">
        <Button
          variant="filled"
          w={canOfferStorage ? undefined : ADD_DATA_INNER_WIDTH}
          component={Link}
          to={Urls.uploadsSettings()}
        >
          {t`Enable uploads`}
        </Button>
        {canOfferStorage && (
          <StoragePurchaseButton location="add-data-modal-csv" />
        )}
      </Group>
    </CSVEmptyState>
  );
}
