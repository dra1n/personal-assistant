(ns build
  "Packages the core and the terminal client as target/ada.jar, which runs without the
  Clojure CLI or this checkout: java -cp target/ada.jar clojure.main -m pa.daemon"
  (:require [clojure.tools.build.api :as b]))

(def ^:private classes "target/classes")

#_{:clj-kondo/ignore [:clojure-lsp/unused-public-var]}
(defn uber [_]
  (let [basis (b/create-basis {:project "deps.edn"})]
    (b/delete {:path "target"})
    (b/copy-dir {:src-dirs   (for [module ["protocol" "core" "ui-tui" "app-tui"]
                                   dir    ["src" "resources"]]
                               (str module "/" dir))
                 :target-dir classes})
    ;; Compiled, so that starting does not take several seconds longer.
    (b/compile-clj {:basis basis :class-dir classes :ns-compile '[pa.daemon pa.app-tui]})
    (b/uber {:basis basis :class-dir classes :uber-file "target/ada.jar"})))
