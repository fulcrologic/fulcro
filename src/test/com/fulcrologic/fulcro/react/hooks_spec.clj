(ns com.fulcrologic.fulcro.react.hooks-spec
  "Tests for CLJ headless hooks emulation."
  (:require
    [com.fulcrologic.fulcro.components :as comp :refer [defsc]]
    [com.fulcrologic.fulcro.data-fetch :as df]
    [com.fulcrologic.fulcro.dom-server :as dom]
    [com.fulcrologic.fulcro.headless :as h]
    [com.fulcrologic.fulcro.headless.hiccup :as hic]
    [com.fulcrologic.fulcro.headless.loopback-remotes :as lr]
    [com.fulcrologic.fulcro.mutations :refer [defmutation]]
    [com.fulcrologic.fulcro.react.hooks :as hooks]
    [fulcro-spec.core :refer [assertions behavior component specification]]))

(declare =>)

;; =============================================================================
;; Test Helper
;; =============================================================================

(defn last-frame-hiccup
  "Get the hiccup representation of the last rendered frame."
  [app]
  (hic/rendered-tree->hiccup (:rendered (h/last-frame app))))

;; =============================================================================
;; Test Components with Hooks
;; =============================================================================

(defsc HookCounter [this _]
  {:query         []
   :ident         (fn [] [:component/id ::hook-counter])
   :initial-state {}}
  (let [[count set-count!] (hooks/use-state 0)]
    (dom/div {:id "counter"}
      (dom/span {:id "count"} (str count))
      (dom/button {:id "increment" :onClick #(set-count! inc)} "+")
      (dom/button {:id "decrement" :onClick #(set-count! dec)} "-")
      (dom/button {:id "reset" :onClick #(set-count! 0)} "Reset"))))

(defsc HookCounterWithInitFn [this _]
  {:query         []
   :ident         (fn [] [:component/id ::hook-counter-init-fn])
   :initial-state {}}
  (let [[count set-count!] (hooks/use-state (fn [] 42))]
    (dom/div {:id "counter-init-fn"}
      (dom/span {:id "count"} (str count))
      (dom/button {:id "increment" :onClick #(set-count! inc)} "+"))))

(def effect-log (atom []))

(defsc HookWithEffect [this _]
  {:query         []
   :ident         (fn [] [:component/id ::hook-with-effect])
   :initial-state {}}
  (let [[count set-count!] (hooks/use-state 0)]
    (hooks/useEffect
      (fn []
        (swap! effect-log conj {:event :mount :count count})
        (fn cleanup []
          (swap! effect-log conj {:event :cleanup :count count})))
      (to-array []))
    (dom/div {:id "effect-component"}
      (dom/span {:id "count"} (str count))
      (dom/button {:id "increment" :onClick #(set-count! inc)} "+"))))

(defsc HookWithDepsEffect [this _]
  {:query         []
   :ident         (fn [] [:component/id ::hook-with-deps-effect])
   :initial-state {}}
  (let [[count set-count!] (hooks/use-state 0)
        [label set-label!] (hooks/use-state "initial")]
    (hooks/useEffect
      (fn []
        (swap! effect-log conj {:event :effect-run :count count})
        (fn cleanup []
          (swap! effect-log conj {:event :effect-cleanup :count count})))
      (to-array [count]))
    (dom/div {:id "deps-effect-component"}
      (dom/span {:id "count"} (str count))
      (dom/span {:id "label"} label)
      (dom/button {:id "increment" :onClick #(set-count! inc)} "+")
      (dom/button {:id "change-label" :onClick #(set-label! "changed")} "Change Label"))))

(defsc HookWithRef [this _]
  {:query         []
   :ident         (fn [] [:component/id ::hook-with-ref])
   :initial-state {}}
  (let [render-count-ref (hooks/use-ref 0)
        [count set-count!] (hooks/use-state 0)]
    ;; Increment render count each render (use CLJC-compatible functions)
    (hooks/set-ref-current! render-count-ref (inc (hooks/ref-current render-count-ref)))
    (dom/div {:id "ref-component"}
      (dom/span {:id "count"} (str count))
      (dom/span {:id "render-count"} (str (hooks/ref-current render-count-ref)))
      (dom/button {:id "increment" :onClick #(set-count! inc)} "+"))))

(defsc HookWithMemo [this _]
  {:query         []
   :ident         (fn [] [:component/id ::hook-with-memo])
   :initial-state {}}
  (let [[a set-a!] (hooks/use-state 1)
        [b set-b!] (hooks/use-state 2)
        [unrelated set-unrelated!] (hooks/use-state "x")
        expensive-value (hooks/use-memo (fn []
                                          (swap! effect-log conj {:event :memo-compute :a a :b b})
                                          (* a b))
                          [a b])]
    (dom/div {:id "memo-component"}
      (dom/span {:id "a"} (str a))
      (dom/span {:id "b"} (str b))
      (dom/span {:id "result"} (str expensive-value))
      (dom/span {:id "unrelated"} unrelated)
      (dom/button {:id "inc-a" :onClick #(set-a! inc)} "Inc A")
      (dom/button {:id "inc-b" :onClick #(set-b! inc)} "Inc B")
      (dom/button {:id "change-unrelated" :onClick #(set-unrelated! "y")} "Change Unrelated"))))

(defsc HookWithCallback [this _]
  {:query         []
   :ident         (fn [] [:component/id ::hook-with-callback])
   :initial-state {}}
  (let [[count set-count!] (hooks/use-state 0)
        callback-ref (hooks/use-ref nil)
        increment-fn (hooks/use-callback (fn [] (set-count! inc)) [set-count!])]
    ;; Track if callback identity changes (use CLJC-compatible functions)
    (when (and (hooks/ref-current callback-ref) (not (identical? (hooks/ref-current callback-ref) increment-fn)))
      (swap! effect-log conj {:event :callback-changed}))
    (hooks/set-ref-current! callback-ref increment-fn)
    (dom/div {:id "callback-component"}
      (dom/span {:id "count"} (str count))
      (dom/button {:id "increment" :onClick increment-fn} "+"))))

;; Root component that can conditionally show/hide the counter
(defsc ConditionalRoot [_ {:ui/keys [show-counter?]}]
  {:query         [:ui/show-counter?]
   :initial-state {:ui/show-counter? true}}
  (dom/div {:id "conditional-root"}
    (when show-counter?
      (let [ui-counter (comp/factory HookCounter)]
        (ui-counter {})))))

;; Root component that can conditionally show/hide a component with effect (for cleanup testing)
(defsc ConditionalEffectRoot [_ {:ui/keys [show-effect?]}]
  {:query         [:ui/show-effect?]
   :initial-state {:ui/show-effect? true}}
  (dom/div {:id "conditional-effect-root"}
    (when show-effect?
      (let [ui-effect (comp/factory HookWithEffect)]
        (ui-effect {})))))

(defmutation toggle-counter [_]
  (action [{:keys [state]}]
    (swap! state update :ui/show-counter? not)))

(defmutation toggle-effect [_]
  (action [{:keys [state]}]
    (swap! state update :ui/show-effect? not)))

(defsc HookCounterRoot [_ _]
  {:query         []
   :initial-state {}}
  (let [ui-counter (comp/factory HookCounter)]
    (dom/div {:id "counter-root"}
      (ui-counter {}))))

(defsc HookCounterInitFnRoot [_ _]
  {:query         []
   :initial-state {}}
  (let [ui-counter (comp/factory HookCounterWithInitFn)]
    (dom/div {:id "counter-init-fn-root"}
      (ui-counter {}))))

(defsc HookEffectRoot [_ _]
  {:query         []
   :initial-state {}}
  (let [ui-effect (comp/factory HookWithEffect)]
    (dom/div {:id "effect-root"}
      (ui-effect {}))))

(defsc HookDepsEffectRoot [_ _]
  {:query         []
   :initial-state {}}
  (let [ui-effect (comp/factory HookWithDepsEffect)]
    (dom/div {:id "deps-effect-root"}
      (ui-effect {}))))

(defsc HookRefRoot [_ _]
  {:query         []
   :initial-state {}}
  (let [ui-ref (comp/factory HookWithRef)]
    (dom/div {:id "ref-root"}
      (ui-ref {}))))

(defsc HookMemoRoot [_ _]
  {:query         []
   :initial-state {}}
  (let [ui-memo (comp/factory HookWithMemo)]
    (dom/div {:id "memo-root"}
      (ui-memo {}))))

(defsc HookCallbackRoot [_ _]
  {:query         []
   :initial-state {}}
  (let [ui-callback (comp/factory HookWithCallback)]
    (dom/div {:id "callback-root"}
      (ui-callback {}))))

;; =============================================================================
;; Tests
;; =============================================================================

(specification "useState"
  (component "basic state"
    (behavior "initializes state with default value"
      (let [app    (h/build-test-app {:root-class HookCounterRoot})
            hiccup (last-frame-hiccup app)]
        (assertions
          "count starts at 0"
          (hic/element-text (hic/find-by-id hiccup "count")) => "0")))

    (behavior "initializes state with function"
      (let [app    (h/build-test-app {:root-class HookCounterInitFnRoot})
            hiccup (last-frame-hiccup app)]
        (assertions
          "count starts at 42 (from init fn)"
          (hic/element-text (hic/find-by-id hiccup "count")) => "42"))))

  (component "state updates"
    (behavior "updates state when setter is called"
      (let [app    (h/build-test-app {:root-class HookCounterRoot})
            hiccup (last-frame-hiccup app)]
        ;; Click increment - auto-renders!
        (hic/click! (hic/find-by-id hiccup "increment"))
        (assertions
          "count is now 1"
          (hic/element-text (hic/find-by-id (last-frame-hiccup app) "count")) => "1")))

    (behavior "supports functional updates"
      (let [app    (h/build-test-app {:root-class HookCounterRoot})
            hiccup (last-frame-hiccup app)]
        ;; Click increment multiple times - each click auto-renders
        (hic/click! (hic/find-by-id hiccup "increment"))
        (hic/click! (hic/find-by-id (last-frame-hiccup app) "increment"))
        (hic/click! (hic/find-by-id (last-frame-hiccup app) "increment"))
        (assertions
          "count is now 3"
          (hic/element-text (hic/find-by-id (last-frame-hiccup app) "count")) => "3")))

    (behavior "state persists across renders"
      (let [app    (h/build-test-app {:root-class HookCounterRoot})
            hiccup (last-frame-hiccup app)]
        ;; Increment to 5 - each click auto-renders
        (dotimes [_ 5]
          (hic/click! (hic/find-by-id (last-frame-hiccup app) "increment")))
        ;; Force additional renders to verify state persists
        (h/render-frame! app)
        (h/render-frame! app)
        (assertions
          "count remains 5 after multiple renders"
          (hic/element-text (hic/find-by-id (last-frame-hiccup app) "count")) => "5")))

    (behavior "can reset to specific value"
      (let [app (h/build-test-app {:root-class HookCounterRoot})]
        ;; Increment a few times - each click auto-renders
        (dotimes [_ 3]
          (hic/click! (hic/find-by-id (last-frame-hiccup app) "increment")))
        ;; Reset to 0 - auto-renders
        (hic/click! (hic/find-by-id (last-frame-hiccup app) "reset"))
        (assertions
          "count is reset to 0"
          (hic/element-text (hic/find-by-id (last-frame-hiccup app) "count")) => "0")))))

(specification "useRef"
  (component "ref persistence"
    (behavior "ref persists across renders and can be mutated"
      (let [app           (h/build-test-app {:root-class HookRefRoot})
            hiccup1       (last-frame-hiccup app)
            render-count1 (hic/element-text (hic/find-by-id hiccup1 "render-count"))]
        ;; Trigger a re-render by changing state - auto-renders!
        (hic/click! (hic/find-by-id hiccup1 "increment"))
        ;; No explicit render-frame! needed - setter auto-renders
        (let [hiccup2       (last-frame-hiccup app)
              render-count2 (hic/element-text (hic/find-by-id hiccup2 "render-count"))]
          (assertions
            "first render count is 1"
            render-count1 => "1"
            "second render count is 2 (ref was mutated and persisted)"
            render-count2 => "2"))))))

(specification "useEffect"
  (component "mount effects"
    (behavior "effect runs on mount"
      (reset! effect-log [])
      (let [app (h/build-test-app {:root-class HookEffectRoot})]
        (assertions
          "effect ran on mount"
          (some #(= (:event %) :mount) @effect-log) => true
          "mount event shows initial count"
          (:count (first (filter #(= (:event %) :mount) @effect-log))) => 0))))

  (component "cleanup effects"
    (behavior "cleanup runs when component unmounts"
      (reset! effect-log [])
      (let [app (h/build-test-app {:root-class ConditionalEffectRoot})]
        ;; Component is mounted, effect should have run
        (assertions
          "effect ran on mount"
          (some #(= (:event %) :mount) @effect-log) => true)
        ;; Now unmount by toggling
        (comp/transact! app [(toggle-effect {})])
        (h/wait-for-idle! app)
        (assertions
          "cleanup ran when component unmounted"
          (some #(= (:event %) :cleanup) @effect-log) => true))))

  (component "dependency tracking"
    (behavior "effect runs when deps change"
      (reset! effect-log [])
      (let [app    (h/build-test-app {:root-class HookDepsEffectRoot})
            hiccup (last-frame-hiccup app)]
        ;; Effect should have run on mount
        (let [initial-count (count (filter #(= (:event %) :effect-run) @effect-log))]
          (assertions
            "effect ran once on mount"
            initial-count => 1)
          ;; Change the count (which is a dep) - auto-renders
          (hic/click! (hic/find-by-id hiccup "increment"))
          (let [after-dep-change (count (filter #(= (:event %) :effect-run) @effect-log))]
            (assertions
              "effect ran again after dep changed"
              after-dep-change => 2)))))

    (behavior "effect does not run when non-deps change"
      (reset! effect-log [])
      (let [app    (h/build-test-app {:root-class HookDepsEffectRoot})
            hiccup (last-frame-hiccup app)]
        ;; Effect should have run on mount
        (let [initial-count (count (filter #(= (:event %) :effect-run) @effect-log))]
          ;; Change the label (which is NOT a dep) - auto-renders
          (hic/click! (hic/find-by-id hiccup "change-label"))
          (let [after-non-dep-change (count (filter #(= (:event %) :effect-run) @effect-log))]
            (assertions
              "effect did not run when non-dep changed"
              after-non-dep-change => initial-count)))))))

(specification "useMemo"
  (component "memoization"
    (behavior "computes value on mount"
      (reset! effect-log [])
      (let [app    (h/build-test-app {:root-class HookMemoRoot})
            hiccup (last-frame-hiccup app)]
        (assertions
          "computed value is correct"
          (hic/element-text (hic/find-by-id hiccup "result")) => "2"
          "memo computed once"
          (count (filter #(= (:event %) :memo-compute) @effect-log)) => 1)))

    (behavior "recomputes when deps change"
      (reset! effect-log [])
      (let [app    (h/build-test-app {:root-class HookMemoRoot})
            hiccup (last-frame-hiccup app)]
        ;; Increment a (a dep) - auto-renders
        (hic/click! (hic/find-by-id hiccup "inc-a"))
        (assertions
          "computed value updated"
          (hic/element-text (hic/find-by-id (last-frame-hiccup app) "result")) => "4"
          "memo recomputed"
          (count (filter #(= (:event %) :memo-compute) @effect-log)) => 2)))

    (behavior "does not recompute when non-deps change"
      (reset! effect-log [])
      (let [app    (h/build-test-app {:root-class HookMemoRoot})
            hiccup (last-frame-hiccup app)]
        (let [initial-compute-count (count (filter #(= (:event %) :memo-compute) @effect-log))]
          ;; Change unrelated state - auto-renders
          (hic/click! (hic/find-by-id hiccup "change-unrelated"))
          (assertions
            "unrelated state changed"
            (hic/element-text (hic/find-by-id (last-frame-hiccup app) "unrelated")) => "y"
            "memo was NOT recomputed"
            (count (filter #(= (:event %) :memo-compute) @effect-log)) => initial-compute-count))))))

(specification "useCallback"
  (component "callback stability"
    (behavior "callback identity is stable when deps don't change"
      (reset! effect-log [])
      (let [app    (h/build-test-app {:root-class HookCallbackRoot})
            hiccup (last-frame-hiccup app)]
        ;; Click increment (which calls the callback but doesn't change deps) - auto-renders
        (hic/click! (hic/find-by-id hiccup "increment"))
        ;; Click again - auto-renders
        (hic/click! (hic/find-by-id (last-frame-hiccup app) "increment"))
        (assertions
          "count increased correctly"
          (hic/element-text (hic/find-by-id (last-frame-hiccup app) "count")) => "2"
          "callback identity did not change (no callback-changed events)"
          (count (filter #(= (:event %) :callback-changed) @effect-log)) => 0)))))

(specification "Multiple hooks in same component"
  (component "hook ordering"
    (behavior "multiple hooks maintain correct state"
      (reset! effect-log [])
      (let [app    (h/build-test-app {:root-class HookMemoRoot})
            hiccup (last-frame-hiccup app)]
        ;; Initial state
        (assertions
          "a starts at 1"
          (hic/element-text (hic/find-by-id hiccup "a")) => "1"
          "b starts at 2"
          (hic/element-text (hic/find-by-id hiccup "b")) => "2"
          "unrelated starts at x"
          (hic/element-text (hic/find-by-id hiccup "unrelated")) => "x")
        ;; Modify each state independently - each click auto-renders
        (hic/click! (hic/find-by-id hiccup "inc-a"))
        (hic/click! (hic/find-by-id (last-frame-hiccup app) "inc-b"))
        (hic/click! (hic/find-by-id (last-frame-hiccup app) "change-unrelated"))
        (let [final-hiccup (last-frame-hiccup app)]
          (assertions
            "a is now 2"
            (hic/element-text (hic/find-by-id final-hiccup "a")) => "2"
            "b is now 3"
            (hic/element-text (hic/find-by-id final-hiccup "b")) => "3"
            "unrelated is now y"
            (hic/element-text (hic/find-by-id final-hiccup "unrelated")) => "y"
            "result is 2*3=6"
            (hic/element-text (hic/find-by-id final-hiccup "result")) => "6"))))))

;; =============================================================================
;; Hook state identity among siblings
;; =============================================================================

(defn- counter-body
  "A use-state counter whose DOM ids are suffixed with `id`; `variant` names the rendering class."
  [id variant]
  (let [[n set-n!] (hooks/use-state 0)]
    (dom/div {:id (str "counter-" id)}
      (dom/span {:id (str "variant-" id)} variant)
      (dom/span {:id (str "count-" id)} (str n))
      (dom/button {:id (str "inc-" id) :onClick #(set-n! inc)} "+"))))

(defsc IdCounter [_ {:counter/keys [id]}]
  {:query [:counter/id]}
  (counter-body id "id-counter"))

(defsc OtherIdCounter [_ {:counter/keys [id]}]
  {:query [:counter/id]}
  (counter-body id "other-counter"))

(def ui-id-counter (comp/factory IdCounter))
(def ui-keyed-counter (comp/factory IdCounter {:keyfn :counter/id}))
(def ui-other-counter (comp/factory OtherIdCounter))

(defmutation set-root-props
  "Merges `params` into the root of app state."
  [params]
  (action [{:keys [state]}]
    (swap! state merge params)))

(defn- count-of
  "The rendered count of the counter with `id` in the app's last frame."
  [app id]
  (hic/element-text (hic/find-by-id (last-frame-hiccup app) (str "count-" id))))

(defn- variant-of
  "The rendering class label of the counter with `id` in the app's last frame."
  [app id]
  (hic/element-text (hic/find-by-id (last-frame-hiccup app) (str "variant-" id))))

(defn- click-inc!
  "Clicks the increment button of the counter with `id` `n` times."
  [app id n]
  (dotimes [_ n]
    (hic/click! (hic/find-by-id (last-frame-hiccup app) (str "inc-" id)))))

(defn- set-root-props!
  "Transacts `props` into the root of app state and waits for the render."
  [app props]
  (comp/transact! app [(set-root-props props)])
  (h/wait-for-idle! app))

(defsc WrappedSiblingsRoot [_ _]
  {:query         []
   :initial-state {}}
  (dom/div {:id "wrapped-root"}
    (dom/div (ui-id-counter {:counter/id "a"}))
    (dom/div (ui-id-counter {:counter/id "b"}))))

(defsc DirectSiblingsRoot [_ _]
  {:query         []
   :initial-state {}}
  (dom/div {:id "direct-root"}
    (ui-id-counter {:counter/id "a"})
    (ui-id-counter {:counter/id "b"})))

(defsc KeyfnListRoot [_ {:ui/keys [order]}]
  {:query         [:ui/order]
   :initial-state {:ui/order ["a" "b" "c"]}}
  (dom/div {:id "keyfn-list"}
    (mapv #(ui-keyed-counter {:counter/id %}) order)))

(defsc ReactKeyListRoot [_ {:ui/keys [order]}]
  {:query         [:ui/order]
   :initial-state {:ui/order ["a" "b" "c"]}}
  (dom/div {:id "react-key-list"}
    (mapv #(ui-id-counter {:counter/id % :react-key %}) order)))

(defn- assert-state-follows-keys!
  "Asserts that each counter's state in a keyed list app rendering `root-class` follows its key."
  [root-class]
  (let [app (h/build-test-app {:root-class root-class})]
    (click-inc! app "a" 1)
    (click-inc! app "b" 2)
    (set-root-props! app {:ui/order ["c" "a" "b"]})
    (assertions
      "state follows its key when the list is reordered"
      [(count-of app "a") (count-of app "b") (count-of app "c")] => ["1" "2" "0"])
    (set-root-props! app {:ui/order ["z" "c" "a" "b"]})
    (assertions
      "an item inserted at the front starts fresh and the others keep their state"
      [(count-of app "z") (count-of app "c") (count-of app "a") (count-of app "b")] => ["0" "0" "1" "2"])
    (set-root-props! app {:ui/order ["z" "c" "b"]})
    (assertions
      "removing an item leaves the state of the items after it intact"
      [(count-of app "z") (count-of app "c") (count-of app "b")] => ["0" "0" "2"])))

(defsc ConditionalSiblingRoot [_ {:ui/keys [show-banner?]}]
  {:query         [:ui/show-banner?]
   :initial-state {:ui/show-banner? true}}
  (dom/div {:id "conditional-sibling-root"}
    (when show-banner? (dom/p {:id "banner"} "Banner"))
    (ui-id-counter {:counter/id "a"})))

(defsc TypeSwapRoot [_ {:ui/keys [variant]}]
  {:query         [:ui/variant]
   :initial-state {:ui/variant :id-counter}}
  (dom/div {:id "type-swap-root"}
    (if (= variant :id-counter)
      (ui-id-counter {:counter/id "a"})
      (ui-other-counter {:counter/id "a"}))))

(specification "Hook state identity among siblings"
  (component "stateful siblings each wrapped in their own DOM element"
    (let [app (h/build-test-app {:root-class WrappedSiblingsRoot})]
      (click-inc! app "a" 2)
      (click-inc! app "b" 1)
      (h/render-frame! app)
      (h/render-frame! app)
      (assertions
        "each counter keeps its own state across renders"
        (count-of app "a") => "2"
        (count-of app "b") => "1")))

  (component "stateful siblings directly under one DOM element (guard: passes on HEAD too)"
    (let [app (h/build-test-app {:root-class DirectSiblingsRoot})]
      (click-inc! app "a" 2)
      (click-inc! app "b" 1)
      (h/render-frame! app)
      (assertions
        "each counter keeps its own state across renders"
        (count-of app "a") => "2"
        (count-of app "b") => "1")))

  (component "keyed siblings in a list, keyed with the factory's :keyfn"
    (assert-state-follows-keys! KeyfnListRoot))

  (component "keyed siblings in a list, keyed with :react-key in props"
    (assert-state-follows-keys! ReactKeyListRoot))

  (component "an unkeyed component after a conditionally rendered sibling of another type"
    (let [app (h/build-test-app {:root-class ConditionalSiblingRoot})]
      (click-inc! app "a" 3)
      (set-root-props! app {:ui/show-banner? false})
      (let [hidden-count (count-of app "a")]
        (set-root-props! app {:ui/show-banner? true})
        (assertions
          "keeps its state when the sibling disappears"
          hidden-count => "3"
          "keeps its state when the sibling reappears"
          (count-of app "a") => "3"))))

  (component "a different component type rendered at the same position"
    (let [app (h/build-test-app {:root-class TypeSwapRoot})]
      (click-inc! app "a" 3)
      (set-root-props! app {:ui/variant :other-counter})
      (let [swapped-variant (variant-of app "a")
            swapped-count   (count-of app "a")]
        (set-root-props! app {:ui/variant :id-counter})
        (assertions
          "renders the new type"
          swapped-variant => "other-counter"
          "starts the new type with fresh state"
          swapped-count => "0"
          "starts the original type fresh again when it comes back"
          (count-of app "a") => "0")))))

;; =============================================================================
;; React slot semantics for hook identity
;; =============================================================================

(defn- child-ids
  "The DOM ids of the children of the element with `id` in the app's last frame."
  [app id]
  (mapv #(hic/element-attr % :id) (hic/element-children (hic/find-by-id (last-frame-hiccup app) id))))

(defsc ConditionalTwinRoot [_ {:ui/keys [show-first?]}]
  {:query         [:ui/show-first?]
   :initial-state {:ui/show-first? true}}
  (dom/div {:id "twin-root"}
    (when show-first? (ui-id-counter {:counter/id "x"}))
    (ui-id-counter {:counter/id "y"})))

(defsc TailAfterListRoot [_ {:ui/keys [order keyed?]}]
  {:query         [:ui/order :ui/keyed?]
   :initial-state {:ui/order ["a" "b"] :ui/keyed? false}}
  (dom/div {:id "tail-root"}
    (if keyed?
      (map #(ui-keyed-counter {:counter/id %}) order)
      (map #(ui-id-counter {:counter/id %}) order))
    (ui-id-counter {:counter/id "tail"})))

(defsc KeyedFragmentRoot [_ {:ui/keys [order]}]
  {:query         [:ui/order]
   :initial-state {:ui/order ["a" "b" "c"]}}
  (dom/div {:id "fragment-root"}
    (map #(comp/fragment {:key %} (ui-id-counter {:counter/id %})) order)))

(defsc VectorRenderingPair [_ {:ui/keys [show-first?]}]
  {:query [:ui/show-first?]}
  [(when show-first? (ui-id-counter {:counter/id "p"}))
   (ui-id-counter {:counter/id "q"})])

(def ui-vector-rendering-pair (comp/factory VectorRenderingPair))

(defsc VectorRenderingRoot [_ {:ui/keys [show-first?]}]
  {:query         [:ui/show-first?]
   :initial-state {:ui/show-first? true}}
  (dom/div {:id "vector-root"}
    (ui-vector-rendering-pair {:ui/show-first? show-first?})))

(defsc ReactFragmentNodeRoot [_ _]
  {:query         []
   :initial-state {}}
  (dom/div {:id "react-fragment-root"}
    (dom/react-fragment-node [(ui-id-counter {:counter/id "f"})])))

(specification "Hook identity follows React's slot rules"
  (component "a nil child keeps its slot"
    (let [app (h/build-test-app {:root-class ConditionalTwinRoot})]
      (click-inc! app "x" 1)
      (click-inc! app "y" 2)
      (set-root-props! app {:ui/show-first? false})
      (let [y-while-hidden (count-of app "y")
            hidden-ids     (child-ids app "twin-root")]
        (set-root-props! app {:ui/show-first? true})
        (assertions
          "the second component keeps its own state while the first is absent"
          y-while-hidden => "2"
          "the hiccup holds only the rendered children (no nil placeholder)"
          hidden-ids => ["counter-y"]
          "the second component keeps its state when the first comes back"
          (count-of app "y") => "2"
          "the first component starts fresh when it comes back"
          (count-of app "x") => "0"))))

  (component "an unkeyed component after an unkeyed map-produced list"
    (let [app (h/build-test-app {:root-class TailAfterListRoot})]
      (click-inc! app "tail" 3)
      (set-root-props! app {:ui/order ["a" "b" "c"]})
      (let [after-grow (count-of app "tail")]
        (set-root-props! app {:ui/order ["a"]})
        (assertions
          "keeps its state when the list grows"
          after-grow => "3"
          "keeps its state when the list shrinks"
          (count-of app "tail") => "3"))))

  (component "an unkeyed component after a keyed map-produced list"
    (let [app (h/build-test-app {:root-class TailAfterListRoot})]
      (set-root-props! app {:ui/keyed? true})
      (click-inc! app "tail" 3)
      (set-root-props! app {:ui/order ["a" "b" "c"]})
      (let [after-grow (count-of app "tail")]
        (set-root-props! app {:ui/order ["a"]})
        (assertions
          "keeps its state when the list grows"
          after-grow => "3"
          "keeps its state when the list shrinks"
          (count-of app "tail") => "3"))))

  (component "keyed comp/fragment items in a list"
    (let [app (h/build-test-app {:root-class KeyedFragmentRoot})]
      (click-inc! app "a" 1)
      (click-inc! app "b" 2)
      (set-root-props! app {:ui/order ["c" "a" "b"]})
      (assertions
        "state follows the fragment's key when the list is reordered"
        [(count-of app "a") (count-of app "b") (count-of app "c")] => ["1" "2" "0"]
        "the fragment adds no node to the hiccup"
        (child-ids app "fragment-root") => ["counter-c" "counter-a" "counter-b"])))

  (component "a vector returned from render"
    (let [app (h/build-test-app {:root-class VectorRenderingRoot})]
      (click-inc! app "p" 1)
      (click-inc! app "q" 2)
      (set-root-props! app {:ui/show-first? false})
      (let [q-while-hidden (count-of app "q")]
        (set-root-props! app {:ui/show-first? true})
        (assertions
          "gives a nil entry its own slot, so the next sibling keeps its state"
          q-while-hidden => "2"
          (count-of app "q") => "2"
          "renders its children in place"
          (child-ids app "vector-root") => ["counter-p" "counter-q"]))))

  (component "a ReactFragment node"
    (let [app (h/build-test-app {:root-class ReactFragmentNodeRoot})]
      (click-inc! app "f" 2)
      (assertions
        "renders the components it holds, with working hook state"
        (count-of app "f") => "2")))

  (component "a stateful component that unmounts and remounts (guard)"
    (let [app (h/build-test-app {:root-class ConditionalRoot})]
      (hic/click! (hic/find-by-id (last-frame-hiccup app) "increment"))
      (comp/transact! app [(toggle-counter {})])
      (let [hidden? (nil? (hic/find-by-id (last-frame-hiccup app) "count"))]
        (comp/transact! app [(toggle-counter {})])
        (assertions
          "is absent while unmounted"
          hidden? => true
          "starts fresh when it remounts"
          (hic/element-text (hic/find-by-id (last-frame-hiccup app) "count")) => "0")))))

;; =============================================================================
;; State updates from mount effects
;; =============================================================================

(defsc MountSetter [_ _]
  {:query         []
   :initial-state {}}
  (let [[loaded set-loaded!] (hooks/use-state "no")]
    (hooks/use-effect
      (fn []
        (swap! effect-log conj {:event :mount-setter})
        (set-loaded! "yes")
        nil)
      [])
    (dom/div {:id "mount-setter"}
      (dom/span {:id "loaded"} loaded))))

(defsc LoadedThing [_ _]
  {:query [:thing/id :thing/label]
   :ident :thing/id})

(defsc LoadOnMountRoot [this {:root/keys [thing]}]
  {:query         [{:root/thing (comp/get-query LoadedThing)}]
   :initial-state {}}
  (hooks/use-effect
    (fn []
      (swap! effect-log conj {:event :load-on-mount})
      (df/load! this :root/thing LoadedThing)
      nil)
    [])
  (dom/div {:id "load-on-mount"}
    (dom/span {:id "thing-label"} (or (:thing/label thing) "none"))))

(specification "State updates from a mount-only effect"
  (component "a state setter called in the effect"
    (reset! effect-log [])
    (let [app (try
                (h/build-test-app {:root-class MountSetter})
                (catch Throwable t t))]
      (assertions
        "lets the app build without error"
        (instance? Throwable app) => false
        "runs the effect exactly once"
        (count (filter #(= :mount-setter (:event %)) @effect-log)) => 1
        "re-renders with the new state"
        (when-not (instance? Throwable app)
          (hic/element-text (hic/find-by-id (last-frame-hiccup app) "loaded"))) => "yes")))

  (component "a state setter called in the effect of a mount-component component"
    (reset! effect-log [])
    (let [mounted (try
                    (h/mount-component (hooks/make-rendering-context) (comp/factory MountSetter) {})
                    (catch Throwable t t))]
      (assertions
        "mounts without error"
        (instance? Throwable mounted) => false
        "runs the effect exactly once"
        (count (filter #(= :mount-setter (:event %)) @effect-log)) => 1
        "re-renders with the new state"
        (when-not (instance? Throwable mounted)
          (hic/element-text (hic/find-by-id (h/current-hiccup mounted) "loaded"))) => "yes")))

  (component "a df/load! issued in the effect"
    (reset! effect-log [])
    (let [requests (atom [])
          app      (try
                     (h/build-test-app {:root-class LoadOnMountRoot
                                        :remotes    {:remote (lr/sync-remote
                                                               (fn [eql]
                                                                 (swap! requests conj eql)
                                                                 {:root/thing {:thing/id 1 :thing/label "Loaded"}}))}})
                     (catch Throwable t t))]
      (assertions
        "lets the app build without error"
        (instance? Throwable app) => false
        "runs the effect exactly once"
        (count (filter #(= :load-on-mount (:event %)) @effect-log)) => 1
        "sends exactly one load"
        (count @requests) => 1
        "renders the loaded data"
        (when-not (instance? Throwable app)
          (hic/element-text (hic/find-by-id (last-frame-hiccup app) "thing-label"))) => "Loaded"))))

;; =============================================================================
;; Object.is semantics for deps and state updates
;; =============================================================================

(defsc DepsByValue [_ _]
  {:query         []
   :initial-state {}}
  (let [[n set-n!] (hooks/use-state 1000)
        [_ set-other!] (hooks/use-state 0)
        label     (str "item-" n)
        big       (* n 1000)
        fresh-map {:n n}
        memoized  (hooks/use-memo (fn [] (swap! effect-log conj {:event :memo}) (str label "!")) [label big])]
    (hooks/use-effect (fn [] (swap! effect-log conj {:event :value-deps}) nil) [label big])
    (hooks/use-effect (fn [] (swap! effect-log conj {:event :map-deps}) nil) [fresh-map])
    (hooks/use-effect (fn [] (swap! effect-log conj {:event :every-render}) nil))
    (dom/div {:id "deps-by-value"}
      (dom/span {:id "memoized"} memoized)
      (dom/span {:id "n"} (str n))
      (dom/button {:id "rerender" :onClick #(set-other! inc)} "Rerender")
      (dom/button {:id "same-n" :onClick #(set-n! 1000)} "Same")
      (dom/button {:id "next-n" :onClick #(set-n! inc)} "Next"))))

(defn- event-count [event]
  (count (filter #(= event (:event %)) @effect-log)))

(specification "Deps and state updates compare like Object.is"
  (reset! effect-log [])
  (let [app (h/build-test-app {:root-class DepsByValue})
        click! (fn [id] (hic/click! (hic/find-by-id (last-frame-hiccup app) id)))]
    (click! "rerender")
    (assertions
      "an effect whose string/number deps are equal by value does not re-run"
      (event-count :value-deps) => 1
      "a memo whose string/number deps are equal by value does not recompute"
      (event-count :memo) => 1
      "an effect whose deps hold a new (equal) map re-runs, since maps compare by identity"
      (event-count :map-deps) => 2)
    (let [frames-before (count (h/render-history app))
          runs-before   (event-count :every-render)]
      (click! "same-n")
      (assertions
        "setting state to an Object.is-equal value does not re-render"
        (count (h/render-history app)) => frames-before
        "setting state to an Object.is-equal value does not re-run effects"
        (event-count :every-render) => runs-before))
    (click! "next-n")
    (assertions
      "a changed value re-runs the effect and recomputes the memo"
      (event-count :value-deps) => 2
      (event-count :memo) => 2
      (hic/element-text (hic/find-by-id (last-frame-hiccup app) "memoized")) => "item-1001!")))

;; =============================================================================
;; use-reducer and use-id
;; =============================================================================

(defn- counter-reducer [state action]
  (case (:type action)
    :inc (update state :n inc)
    :dec (update state :n dec)
    state))

(defsc ReducerCounter [_ {:counter/keys [id]}]
  {:query [:counter/id]}
  (let [[state dispatch!] (hooks/use-reducer counter-reducer {:n 0})
        [lazy _] (hooks/use-reducer counter-reducer 5 (fn [n] {:n (* 2 n)}))]
    (dom/div {:id (str "reducer-" id)}
      (dom/span {:id (str "reducer-n-" id)} (str (:n state)))
      (dom/span {:id (str "reducer-lazy-" id)} (str (:n lazy)))
      (dom/button {:id (str "reducer-inc-" id) :onClick #(dispatch! {:type :inc})} "+")
      (dom/button {:id (str "reducer-dec-" id) :onClick #(dispatch! {:type :dec})} "-"))))

(def ui-reducer-counter (comp/factory ReducerCounter))

(defsc ReducerRoot [_ _]
  {:query         []
   :initial-state {}}
  (dom/div (ui-reducer-counter {:counter/id "a"}) (ui-reducer-counter {:counter/id "b"})))

(defsc IdUser [_ {:counter/keys [id]}]
  {:query [:counter/id]}
  (let [id-1 (hooks/use-id)
        id-2 (hooks/use-id)]
    (dom/div {:id (str "id-user-" id)}
      (dom/span {:id (str "id-1-" id)} id-1)
      (dom/span {:id (str "id-2-" id)} id-2))))

(def ui-id-user (comp/factory IdUser))

(defsc IdRoot [_ _]
  {:query         []
   :initial-state {}}
  (dom/div (ui-id-user {:counter/id "a"}) (ui-id-user {:counter/id "b"})))

(specification "use-reducer"
  (let [app    (h/build-test-app {:root-class ReducerRoot})
        text   (fn [id] (hic/element-text (hic/find-by-id (last-frame-hiccup app) id)))
        click! (fn [id] (hic/click! (hic/find-by-id (last-frame-hiccup app) id)))]
    (assertions
      "starts from the initial arg"
      (text "reducer-n-a") => "0"
      "starts from (init initial-arg) when given an init fn"
      (text "reducer-lazy-a") => "10")
    (click! "reducer-inc-a")
    (click! "reducer-inc-a")
    (click! "reducer-dec-b")
    (assertions
      "applies the reducer to each dispatched action and re-renders"
      (text "reducer-n-a") => "2"
      "keeps each component's reducer state separate"
      (text "reducer-n-b") => "-1")))

(specification "use-id"
  (let [app      (h/build-test-app {:root-class IdRoot})
        text     (fn [id] (hic/element-text (hic/find-by-id (last-frame-hiccup app) id)))
        all-ids  (fn [] (mapv text ["id-1-a" "id-2-a" "id-1-b" "id-2-b"]))
        first-ids (all-ids)]
    (h/render-frame! app)
    (assertions
      "is stable across renders"
      (all-ids) => first-ids
      "is unique per component and per call"
      (count (set first-ids)) => 4
      "looks like a React id"
      (every? #(re-matches #":r.+:" %) first-ids) => true)))
