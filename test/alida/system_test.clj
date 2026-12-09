(ns alida.system-test
  (:require [alida.system :as system]
            [clojure.test :refer [deftest is]]
            [integrant.core :as ig]))

(deftest system-config-uses-json-console-logs
  (is (= {:type :console-json}
         (:alida/log (system/system-config "alida.yml")))))

(deftest system-keeps-alida-vector-event-names
  (let [sys (ig/init (dissoc (system/system-config "alida.yml") :alida/config :alida/log))]
    (is (= {:retry {:namespace "alida.retry"}
            :verify {:namespace "alida.crawl" :prefix "verification-"}}
           (:alida/event-names sys)))))
