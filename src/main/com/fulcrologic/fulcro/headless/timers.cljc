(ns com.fulcrologic.fulcro.headless.timers
  "Timer control for deterministic timeout testing.

   This namespace provides utilities for mocking and controlling timers
   in Fulcro tests. This is particularly useful for testing:

   - UI State Machine timeouts
   - Dynamic routing delay/error timers
   - Debounced operations
   - Any code that uses `com.fulcrologic.fulcro.algorithms.scheduling/defer`

   Example:
   ```clojure
   (with-mock-timers
     (uism/begin! app LoginMachine ::login {:actor/form LoginForm} {})
     (uism/trigger! app ::login :submit {:username \"test\"})

     ;; Advance time to trigger timeout
     (advance-time! 5001)

     ;; Timer callbacks have now fired
     (is (= :error (uism/get-active-state app ::login))))
   ```"
  (:require
    [com.fulcrologic.fulcro.algorithms.scheduling :as sched]))

(def ^:dynamic *mock-time*
  "When bound, holds the current mock time in milliseconds."
  nil)

(def ^:dynamic *pending-timers*
  "When bound, holds an atom containing pending timer entries.
   Each entry: {:id unique-id :fire-at ms :callback fn :active volatile}"
  nil)

(def ^:dynamic *timer-id-counter*
  "Counter for generating unique timer IDs."
  nil)

(defn- next-timer-id []
  (swap! *timer-id-counter* inc))

(defn mock-time
  "Get the current mock time, or real time if not mocking."
  []
  (if *mock-time*
    @*mock-time*
    #?(:clj  (System/currentTimeMillis)
       :cljs (.now js/Date))))

(defn pending-timers
  "Get all pending timers when in mock mode.
   Returns nil if not in mock mode."
  []
  (when *pending-timers*
    @*pending-timers*))

(defn pending-timer-count
  "Get the count of pending timers."
  []
  (count (pending-timers)))

(defn- fire-timer!
  "Fire a single timer entry, removing it from pending. Skips (and returns false for) a timer that has been
   cancelled; returns true when the callback ran."
  [{:keys [id callback active]}]
  (if @active
    (do
      (swap! *pending-timers* (fn [timers] (filterv #(not= id (:id %)) timers)))
      (try
        (callback)
        (catch #?(:clj Exception :cljs :default) e
          (throw (ex-info "Timer callback threw exception"
                   {:timer-id id}
                   e))))
      true)
    false))

(defn- next-due-timer
  "Returns the pending timer with the earliest fire-at that is at or before `limit` (ties broken by
   scheduling order), or nil if none is due."
  [limit]
  (reduce
    (fn [best {:keys [fire-at id] :as timer}]
      (if (and (<= fire-at limit)
            (or (nil? best)
              (< fire-at (:fire-at best))
              (and (= fire-at (:fire-at best)) (< id (:id best)))))
        timer
        best))
    nil
    @*pending-timers*))

(defn- run-clock-to!
  "Moves the mock clock to `target`, firing every timer due at or before `target` one at a time in fire-at
   order. The clock is set to each timer's fire-at while its callback runs (never moving backwards), so
   timers scheduled by a callback are relative to that fire time and also fire if they fall inside the
   window. Timers cancelled by an earlier callback do not fire. Leaves the clock at `target`."
  [target]
  (when (< target @*mock-time*)
    (reset! *mock-time* target))
  (loop []
    (when-let [{:keys [fire-at] :as timer} (next-due-timer target)]
      (swap! *mock-time* max fire-at)
      (fire-timer! timer)
      (recur)))
  (reset! *mock-time* target))

(defn advance-time!
  "Advance the mock time by the given number of milliseconds.
   Fires, in fire-at order, every timer whose time comes within the window, including timers scheduled
   by callbacks during the advance. Each callback sees the clock at its own fire time.

   Returns the new mock time."
  [ms]
  (when-not *mock-time*
    (throw (#?(:clj IllegalStateException. :cljs js/Error.) "advance-time! called outside of with-mock-timers")))
  (run-clock-to! (+ @*mock-time* ms))
  @*mock-time*)

(defn set-time!
  "Set the mock time to an absolute value.
   Fires timers whose time has come exactly as `advance-time!` does.

   Returns the new mock time."
  [ms]
  (when-not *mock-time*
    (throw (#?(:clj IllegalStateException. :cljs js/Error.) "set-time! called outside of with-mock-timers")))
  (run-clock-to! ms)
  @*mock-time*)

(defn fire-all-timers!
  "Fire all pending timers immediately, regardless of their scheduled time.
   Timers are fired in order of their scheduled time.

   Timers cancelled by an earlier callback are skipped, and timers scheduled by callbacks remain pending.

   Returns the number of timers fired."
  []
  (when-not *pending-timers*
    (throw (#?(:clj IllegalStateException. :cljs js/Error.) "fire-all-timers! called outside of with-mock-timers")))
  (let [timers (sort-by (juxt :fire-at :id) @*pending-timers*)]
    (reduce (fn [fired timer] (if (fire-timer! timer) (inc fired) fired)) 0 timers)))

(defn clear-timers!
  "Cancel and remove all pending timers without firing them.

   Returns the number of timers cleared."
  []
  (when-not *pending-timers*
    (throw (#?(:clj IllegalStateException. :cljs js/Error.) "clear-timers! called outside of with-mock-timers")))
  (let [timers @*pending-timers*
        count  (count timers)]
    (doseq [{:keys [active]} timers]
      (vreset! active false))
    (reset! *pending-timers* [])
    count))

(defn next-timer-at
  "Get the fire-at time of the next pending timer, or nil if none."
  []
  (when-let [timers (seq (pending-timers))]
    (:fire-at (first (sort-by :fire-at timers)))))

(defn advance-to-next-timer!
  "Advance time to the next pending timer and fire it.
   Returns the new mock time, or nil if no timers pending."
  []
  (when-let [next-time (next-timer-at)]
    (set-time! next-time)))

(defn ^:no-doc mock-defer
  "Mock implementation of sched/defer that queues timers for manual control.
   Internal use - not part of public API."
  [f tm]
  (let [active   (volatile! true)
        timer-id (next-timer-id)
        fire-at  (+ @*mock-time* tm)
        cancel   (fn []
                   (vreset! active false)
                   (swap! *pending-timers*
                     (fn [timers] (filterv #(not= timer-id (:id %)) timers))))]
    (swap! *pending-timers* conj {:id       timer-id
                                  :fire-at  fire-at
                                  :callback f
                                  :active   active
                                  :delay-ms tm})
    cancel))

(defmacro with-mock-timers
  "Execute body with mocked timers.

   Within this block:
   - All calls to `sched/defer` are captured instead of actually scheduling
   - Use `advance-time!` to move time forward and trigger timers
   - Use `fire-all-timers!` to fire all pending timers immediately
   - Use `pending-timers` to inspect what's scheduled

   Example:
   ```clojure
   (with-mock-timers
     ;; Start something that sets a timeout
     (uism/trigger! app ::login :submit {})

     ;; Check that a timer was scheduled
     (is (= 1 (pending-timer-count)))

     ;; Advance time to fire the timer
     (advance-time! 5000)

     ;; Timer callback has now executed
     (is (= :timeout-state (uism/get-active-state app ::login))))
   ```"
  [& body]
  `(binding [*mock-time*        (atom 0)
             *pending-timers*   (atom [])
             *timer-id-counter* (atom 0)]
     (with-redefs [sched/defer mock-defer]
       ~@body)))

(defmacro with-mock-timers-from
  "Like `with-mock-timers` but starts at a specific time.

   Example:
   ```clojure
   (with-mock-timers-from 1000
     (advance-time! 500)
     (is (= 1500 (mock-time))))
   ```"
  [start-time & body]
  `(binding [*mock-time*        (atom ~start-time)
             *pending-timers*   (atom [])
             *timer-id-counter* (atom 0)]
     (with-redefs [sched/defer mock-defer]
       ~@body)))

(defn timer-info
  "Get information about pending timers.
   Returns a sequence of maps with :delay-ms and :fire-at keys."
  []
  (map #(select-keys % [:delay-ms :fire-at]) (pending-timers)))

(defn has-timer-with-delay?
  "Check if there's a pending timer with approximately the given delay.
   Useful for verifying the correct timeout was scheduled."
  [delay-ms & {:keys [tolerance] :or {tolerance 10}}]
  (some #(<= (abs (- delay-ms (:delay-ms %))) tolerance)
    (pending-timers)))
