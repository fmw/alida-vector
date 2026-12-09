(ns alida.main
  (:gen-class)
  (:require [alida.cli :as cli]
            [alida.core.llm.azure-openai]
            [alida.core.llm.openai]
            [alida.core.llm.vertex-ai]
            [alida.embed.azure-openai]
            [alida.embed.openai]
            [alida.embed.vertex-ai]
            [alida.source.jira-service-management]
            [alida.source.gcs]
            [alida.source.local]
            [alida.source.s3]
            [alida.source.webdriver]
            [alida.source.website]))

(defn -main
  [& argv]
  (let [{:keys [exit-code message]} (cli/run argv)]
    (when (seq message)
      (binding [*out* (if (zero? exit-code) *out* *err*)]
        (println message)))
    (shutdown-agents)
    (System/exit exit-code)))
