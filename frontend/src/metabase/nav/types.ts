import type {
  CollectionEssentials,
  CollectionId,
  CollectionItem,
  IconName,
} from "metabase-types/api";

export type NavbarCollection = {
  id: CollectionId;
  name: CollectionItem["name"];
  type?: CollectionItem["type"];
  authority_level?: CollectionItem["authority_level"];
  personal_owner_id?: CollectionItem["personal_owner_id"];
  is_remote_synced?: CollectionItem["is_remote_synced"];
  is_library_root?: CollectionItem["is_library_root"];
  is_sample?: CollectionItem["is_sample"];
  can_write?: CollectionItem["can_write"];
  here?: CollectionItem["here"];
  below?: CollectionItem["below"];
  children?: NavbarCollection[];
  non_navigable?: boolean;
};

type CollectionBreadcrumbCrumb = {
  kind: "collection";
  collection: CollectionEssentials;
  onClick?: () => void;
};

type StaticBreadcrumbCrumb = {
  kind: "static";
  key: string;
  icon: IconName;
  label: string;
  to?: string;
  onClick?: () => void;
};

export type BreadcrumbCrumb = CollectionBreadcrumbCrumb | StaticBreadcrumbCrumb;
