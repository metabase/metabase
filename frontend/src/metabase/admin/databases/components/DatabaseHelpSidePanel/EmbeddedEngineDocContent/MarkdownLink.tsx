import type { ComponentProps } from "react";

import { Link } from "metabase/common/components/Link";
import CS from "metabase/css/core/index.css";
import { useSelector } from "metabase/redux";
import type { State } from "metabase/redux/store";
import { getDocsUrl } from "metabase/selectors/settings";

export const MarkdownLink = ({ href, children }: ComponentProps<"a">) => {
  const parsedUrl = useSelector((state) => getParsedMDLinkUrl(state, href));

  return (
    <Link to={parsedUrl} className={CS.link} target="_blank">
      {children}
    </Link>
  );
};

const getParsedMDLinkUrl = (state: State, href?: string) => {
  if (href?.includes(".md") && !href?.startsWith("http")) {
    const [relativeDocPath, anchor] = href.replace(".md", "").split("#");
    return getDocsUrl(state, {
      page: `databases/connections/${relativeDocPath}`,
      anchor,
      utm: {
        utm_campaign: "databases",
        utm_content: "database_help_panel-engine_docs",
      },
    });
  }

  return href || "";
};
