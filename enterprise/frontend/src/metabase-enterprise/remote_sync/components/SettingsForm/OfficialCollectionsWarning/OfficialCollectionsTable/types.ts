import type { CollectionId } from "metabase-types/api";

export type OfficialCollectionsTableRow = {
  id: CollectionId;
  name: string;
  isOfficial: boolean;
  children: OfficialCollectionsTableRow[];
};
