import type { ReactNode } from "react";

import { usePageTitle } from "metabase/hooks/use-page-title";
import { useParams } from "metabase/router";
import { Box } from "metabase/ui";
import { useGetDataAppQuery } from "metabase-enterprise/api";

import S from "./DataAppLayout.module.css";

interface DataAppLayoutProps {
  children: ReactNode;
}

export function DataAppLayout({ children }: DataAppLayoutProps) {
  const { slug = "" } = useParams<{ slug: string }>();
  const { data: app } = useGetDataAppQuery(slug, { skip: slug.length === 0 });

  usePageTitle(app?.name ?? "", { titleIndex: 1 });

  return (
    <Box className={S.root}>
      {/* Key on the app slug so navigating between apps remounts the host (and
          its iframe) with the new app. Sub-path mirroring keeps the same
          `:slug`, so internal navigation never triggers a reload. */}
      <Box key={slug} className={S.content}>
        {children}
      </Box>
    </Box>
  );
}
