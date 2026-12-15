import { t } from "ttag";

import databasesImage from "assets/img/empty-states/databases.svg?url";
import { getUserIsAdmin } from "metabase/current-user";
import { DatabaseEngineList } from "metabase/databases/components/DatabaseEngineList";
import { RETURN_TO_SETUP_GUIDE_PARAM } from "metabase/embedding/constants";
import { useSelector } from "metabase/redux";
import { useNavigate } from "metabase/router";
import { Center } from "metabase/ui";

import { ContactAdminAlert } from "../../ContactAdminAlert";
import { AddDataEmptyState } from "../AddDataEmptyState";

import { trackDatabaseSelect } from "./analytics";

type DatabasesPanelProps = {
  /** Path of the setup guide that opened this, so the flow can return there. */
  returnToSetupGuide?: string;
};

export function DatabasesPanel({ returnToSetupGuide }: DatabasesPanelProps) {
  const isAdmin = useSelector(getUserIsAdmin);
  const navigate = useNavigate();

  const handleDatabaseSelect = (key: string) => {
    trackDatabaseSelect(key);
    const params = new URLSearchParams({ engine: key });
    if (returnToSetupGuide) {
      params.set(RETURN_TO_SETUP_GUIDE_PARAM, returnToSetupGuide);
    }
    navigate(`/admin/databases/create?${params.toString()}`);
  };

  if (!isAdmin) {
    return <DatabasesEmptyState />;
  }
  return <DatabaseEngineList onSelect={handleDatabaseSelect} />;
}

function DatabasesEmptyState() {
  return (
    <AddDataEmptyState
      title={t`Add a database`}
      subtitle={t`Start exploring in minutes. We support more than 20 data connectors.`}
      illustration={<Center component="img" src={databasesImage} w="3rem" />}
    >
      <ContactAdminAlert reason="add-database" />
    </AddDataEmptyState>
  );
}
