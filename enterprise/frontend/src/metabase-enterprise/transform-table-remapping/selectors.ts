import { getUserIsAdmin } from "metabase/current-user";

export const canAccessTransformTableRemappings = getUserIsAdmin;
