(ns ^:parallel metabase.oauth-server.display-test
  (:require
   [clojure.test :refer [are deftest testing]]
   [metabase.oauth-server.display :as display]))

(set! *warn-on-reflection* true)

(deftest client-display-name-test
  (testing "nothing, or nothing visible, is no name"
    (are [stored] (nil? (display/client-display-name stored))
      nil
      ""
      "   "
      "\u00A0\u00A0"
      "\u2067\u200F\u061C"
      "\u200B"
      "\u200D\u200C"
      "\u3164"
      "\u2800"))
  (are [stored shown] (= shown (display/client-display-name stored))
    " Heron CLI "                                 "Heron CLI"
    "\u00A0Heron CLI\u3000"                       "Heron CLI"
    "\u200DHeron CLI\u200C"                       "Heron CLI"
    ;; direction controls
    "Notes \u202E ppA"                            "Notes  ppA"
    "\u202AHeron\u202C \u2066CLI\u2069\u200E"     "Heron CLI"
    ;; other format characters: zero width space, word joiner, byte order mark, soft hyphen, Mongolian vowel separator
    ;; and a tag character
    "Heron\u200B\u2060\uFEFF\u00AD\u180E CLI\uDB40\uDC41" "Heron CLI"
    ;; controls, and line and paragraph separators
    "Heron\n\u0085\u2028\u2029 CLI"              "Heron CLI"
    ;; joiners inside a name stay: an emoji sequence, and a Persian word
    "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 Family" "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67 Family"
    "\u0645\u06CC\u200C\u062E\u0648\u0627\u0647\u0645"        "\u0645\u06CC\u200C\u062E\u0648\u0627\u0647\u0645")
  (testing "a long name is cut by code points, so no half of a surrogate pair is left"
    (are [stored shown] (= shown (display/client-display-name stored))
      (apply str (repeat 100 "a"))            (str (apply str (repeat 63 "a")) "\u2026")
      (apply str (repeat 100 "\uD83D\uDE00")) (str (apply str (repeat 63 "\uD83D\uDE00")) "\u2026"))))

(deftest redirect-destinations-test
  (are [uris destinations] (= destinations (display/redirect-destinations uris))
    ["https://example.com/callback"]                         {:local-app? false, :web-hosts ["example.com"]}
    ["https://Example.com/a" "https://example.com/b"]        {:local-app? false, :web-hosts ["example.com"]}
    ["http://127.0.0.1:8765/callback"]                       {:local-app? true, :web-hosts []}
    ["http://localhost/callback" "http://[::1]:8765/cb"]     {:local-app? true, :web-hosts []}
    ["com.example.heron:/oauth/callback"]                    {:local-app? true, :web-hosts []}
    ["Com.Example.Heron://oauth/callback"]                   {:local-app? true, :web-hosts []}
    ;; a private-use scheme that carries a web URI
    ["com.example.heron://open?url=https://attacker.example"] {:local-app? false, :web-hosts ["com.example.heron://open"]}
    ;; schemes that are not private-use, browser hand-offs among them
    ["cursor://anysphere.cursor-retrieval/oauth"]            {:local-app? false, :web-hosts ["cursor://anysphere.cursor-retrieval"]}
    ["x-safari-https://attacker.example/cb"]                 {:local-app? false, :web-hosts ["x-safari-https://attacker.example"]}
    ["googlechrome://attacker.example/cb"]                   {:local-app? false, :web-hosts ["googlechrome://attacker.example"]}
    ["microsoft-edge-https://attacker.example/cb"]           {:local-app? false, :web-hosts ["microsoft-edge-https://attacker.example"]}
    ["firefox://open-url?url=https://attacker.example/cb"]   {:local-app? false, :web-hosts ["firefox://open-url"]}
    ["intent://attacker.example/cb"]                         {:local-app? false, :web-hosts ["intent://attacker.example"]}
    ["ftp://attacker.example/cb"]                            {:local-app? false, :web-hosts ["ftp://attacker.example"]}
    ["heron:/oauth/callback"]                                {:local-app? false, :web-hosts ["heron:"]}
    ["microsoft-edge:https://attacker.example/cb"]           {:local-app? false, :web-hosts ["attacker.example"]}
    ["microsoft-edge://https://attacker.example/cb"]         {:local-app? false, :web-hosts ["attacker.example"]}
    ["x-browser:HTTPS%3A//attacker.example/cb"]              {:local-app? false, :web-hosts ["attacker.example"]}
    ["microsoft-edge:http://127.0.0.1:8765/cb"]              {:local-app? true, :web-hosts []}
    ;; a web URI whose host cannot be read
    ["microsoft-edge:https:no-host"]                         {:local-app? false, :web-hosts ["microsoft-edge:"]}
    ["microsoft-edge:https://evil_x.example/cb"]             {:local-app? false, :web-hosts ["microsoft-edge:"]}
    ["microsoft-edge:https://evil.example/cb%20"]            {:local-app? false, :web-hosts ["microsoft-edge:"]}
    ;; a web URI whose host depends on whether it is decoded first
    ["microsoft-edge:https://good.example%2F@evil.example/cb"] {:local-app? false, :web-hosts ["microsoft-edge:"]}
    ["http://127.0.0.1/cb" "https://claude.ai/cb"]           {:local-app? true, :web-hosts ["claude.ai"]}
    ["https://evil.example@good.example/cb"]                 {:local-app? false, :web-hosts ["good.example"]}
    ["not a uri" "/relative/callback"]                       {:local-app? false, :web-hosts []}
    []                                                       {:local-app? false, :web-hosts []}))
