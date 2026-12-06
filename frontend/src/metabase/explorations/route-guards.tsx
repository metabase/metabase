import { useUserMetabotPermissions } from "metabase/metabot/hooks";
import { useSelector } from "metabase/redux";
import { Navigate, Outlet } from "metabase/router";
import { getSettingsLoading } from "metabase/settings";

export const CanCreateExploration = () => {
  const { hasNlqAccess, isLoading } = useUserMetabotPermissions();
  const areSettingsLoading = useSelector(getSettingsLoading);

  if (areSettingsLoading || isLoading) {
    return null;
  }

  if (!hasNlqAccess) {
    return <Navigate to="/unauthorized" replace />;
  }

  return <Outlet />;
};
