// Generated from the app's question files by `mb data-app generate-queries <slug>`. Do not edit: change those files and run the command again.
import { defineQuery } from "@metabase/embedding-sdk-react/data-app";

export const teamList = defineQuery({
  entityId: "teamsAppTeamList00001",
  columns: {
    team_name: {
      type: "column",
      name: "team_name",
      displayName: "Team Name",
      jsType: "string",
    },
    score: {
      type: "column",
      name: "score",
      displayName: "Score",
      jsType: "number",
    },
  },
});
