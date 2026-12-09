(ns alida.system
  (:require [alida.config :as config]
            [alida.core.system :as core-system]
            [integrant.core :as ig]))

(def event-names
  "Deployed log queries and alerts match these mulog event names."
  {:retry {:namespace "alida.retry"}
   :verify {:namespace "alida.crawl" :prefix "verification-"}})

(defn system-config
  [config-path]
  (assoc (core-system/system-config config-path config/load-config)
         :alida/event-names event-names))

(defmethod ig/init-key :alida/event-names
  [_ names]
  names)
