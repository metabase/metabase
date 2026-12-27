import { getUserIsAdmin } from "metabase/current-user";

export const canAccessTableRemappings = getUserIsAdmin;

export const canCreateTableRemappings = getUserIsAdmin;

export const canDeleteTableRemappings = getUserIsAdmin;
