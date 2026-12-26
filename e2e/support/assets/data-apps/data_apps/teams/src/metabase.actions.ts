// Generated from the app's action files by `mb data-app generate-actions <slug>`. Do not edit: change those files and run the command again.
import { defineAction } from "@metabase/embedding-sdk-react/data-app";

export const addTeam = defineAction({
  entityId: "teamsAppAddTeam000001",
  kind: "row/create",
  parameters: {
    team_name: { jsType: "string", required: true },
    score: { jsType: "number", required: false },
    status: { jsType: "string", required: false },
    created_at: { jsType: "Date", required: false },
    updated_at: { jsType: "Date", required: false },
  },
});
