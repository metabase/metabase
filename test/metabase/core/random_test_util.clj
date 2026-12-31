(ns metabase.core.random-test-util
  "Samples of the random number generators that every copy of a process starts with in the same state."
  (:require
   [metabase.test.util.random :as tu.random])
  (:import
   (java.util.concurrent ThreadLocalRandom)))

(set! *warn-on-reflection* true)

(defn random-numbers
  "The next number from each generator, by name."
  []
  {:rand-int       (rand-int Integer/MAX_VALUE)
   :shuffle        (shuffle (range 20))
   :this-thread    (.nextInt (ThreadLocalRandom/current))
   :new-thread     (let [number (promise)]
                     (.start (Thread. ^Runnable #(deliver number (.nextInt (ThreadLocalRandom/current)))))
                     @number)
   :test-generator (tu.random/rand-int Integer/MAX_VALUE)})
