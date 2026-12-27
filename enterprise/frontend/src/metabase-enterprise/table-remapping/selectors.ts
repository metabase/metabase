import { getUserIsAdmin } from "metabase/current-user";

export const canAccessTableRemappings = getUserIsAdmin;
