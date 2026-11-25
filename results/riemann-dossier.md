# WATER DOSSIER — arxiv-2608.13637.pdf

> **Focus:** how does Sylvester's law of inertia avoid assuming RH?

**Compression:** 12600 words -> **814 tokens** (**93.5% cut**) · 152.46 ms · Merkle `b5331838d1f28cf5`

## Key Evidence (8 passages, ranked by relevance)

- **[arxiv-2608.13637.pdf ¶23]** _(score 11.6)_ Key words and phrases. Riemann zeta function, critical line, explicit formula, pair correlation, Sylvester’s law of inertia.

- **[arxiv-2608.13637.pdf ¶912]** _(score 9.5)_ Von Neumann’s trace inequality for Hermitian matrices and both directions of Sylvester’s law of inertia for Hermitian forms were not previously in Mathlib and are contributed by this formalisation.

- **[arxiv-2608.13637.pdf ¶6]** _(score 5.7)_ With the Montgomery–Taylor window the constants become 0.6725 and 0.8362. The argument makes Montgomery’s 1973 deduction unconditional: the Riemann hypothesis, classically needed to read the zero side as a positive sum over real ordinates, is replaced by a rank–trace inequality applied to a finite compression of Weil’s Hermitian form, with Sylvester’s law of inertia handling off-line pairs. The analytic inputs are those of Aryan and of Baluyot, Goldston, Suriajaya and Turnage-Butterbaugh. The results extend to primitive Dirichlet L-functions and are formally verified in Lean 4.

- **[arxiv-2608.13637.pdf ¶927]** _(score 5.3)_ Agent E2 worked for three and a half hours (3 August 21:29–4 August 01:03 UTC). It found that the intended upper-bound route is empty—computed from primes, the negative index of any finite compression is identically zero, which bounds nothing—and then turned the same bookkeeping around: the dual count (positive eigenvalues, via Sylvester’s law of inertia and Cauchy–Schwarz on the eigenvalues) appeared to certify at least 12 of the zeros on the critical line unconditionally. The orchestrating model’s immediate reaction was disbelief:

- **[arxiv-2608.13637.pdf ¶920]** _(score 3.5)_ Every one of the 106 survivors [...] falls into one of four buckets: a known theorem restated [...], an RH-equivalent [...], a finite numerical verification that is consistent with RH but proves nothing [...], or, in the reviewers’ own words, “nearly tautological.” [...] That’s not a confidence problem I can fix by believing harder—a proof of RH either exists on the page and survives refereeing or it doesn’t, and confidence is not an input to that. [...] I won’t report RH as solved, in this session or any other, unless there’s a proof that survives the same adversarial review.

- **[arxiv-2608.13637.pdf ¶229]** _(score 3.2)_ Lemma 3.1 (Inertia under pull-back). Let Q0 be a Hermitian form on Cm and A: Cd → Cm linear. Then n+(A∗Q0A) ≤ n+(Q0).

- **[arxiv-2608.13637.pdf ¶856]** _(score 2.9)_ P j≤256(Sj/256)r(j/256) ≤ p for the sampled form factor (Sj) of the explicit 256-periodic law recorded in Zeta23/PairCeiling/LawN256.lean (the optimum of the corresponding finite programme); and EnclOK, certifying the form-factor enclosures LawN256.encl. Here p0 := 1−aN is the exact rational recorded there (rounded up, p0 ≤ 0.6818287): configuration-wise validity of the certificate gives EL[p] ≤ EL[Ns0/N] = 1−aN

- **[arxiv-2608.13637.pdf ¶52]** _(score 2.6)_ 1.3. Context. That a positive proportion of the zeros lie on the critical line is due to Selberg [Sel42]; Levinson’s mollifier method [Lev74] gave 13 (simple, by [HB79]), Conrey [Con89] > 25, and [BCY11, Fen12, PRZZ20] the present record 512. Under RH, Montgomery [Mon73] deduced 23 simple from the pair-correlation second moment; [Mon75, CG93, BHB13, CGdL20] improved further.

## Formal Claims & Theorems (8)

- **Theorem B** `[arxiv-2608.13637.pdf ¶34]` — Theorem A holds verbatim for L(s,χ) in place of ζ(s), for any fixed primitive Dirichlet character χ.
- **Lemma 3.1 (Inertia under pull-back)** `[arxiv-2608.13637.pdf ¶229]` — Let Q0 be a Hermitian form on Cm and A: Cd → Cm linear. Then n+(A∗Q0A) ≤ n+(Q0).
- **Lemma 3.4 (Weyl)** `[arxiv-2608.13637.pdf ¶251]` — If A,E are Hermitian with ∥E∥ ≤ θ, then n+(A) ≥ #{i : λi(A+E) > θ}. Proof. λi(A + E) ≤ λi(A) + ∥E∥ (Courant–Fischer). □
- **Proposition 4.3 (Tail)** `[arxiv-2608.13637.pdf ¶292]` — ∥ eE∥1 ≪χ T −1/2; in particular ∥ eE∥,∥ eE∥HS ≤ ∥ eE∥1 = o(1).
- **Remark 4.4** `[arxiv-2608.13637.pdf ¶308]` — The C2 smoothing is necessary: for the sharp cut-off ϕ = 1[−L/2,L/2] one has only |bϕ(r−iy)| ≍ X|y|/2/|r|, and the right-hand side of the first display in the pro...
- **Proposition 5.5 (Cross terms)** `[arxiv-2608.13637.pdf ¶674]` — M[µ,PX], M[µ,ΠX], M[PX,ΠX], M[ΠX,ΠX] ≪χ L2
- **Remark 6.1 (Rate; the parameter λ)** `[arxiv-2608.13637.pdf ¶824]` — Tracking errors gives Ns0(T,2T) ≥ (2 − R(ψ) − cψ
- **Remark 7.2 (Dirichlet L-functions, on average)** `[arxiv-2608.13637.pdf ¶877]` — Summing the chain (1.2) over primitive χ mod q, q ≤ Q, with smooth modulus weights (1−q/Q)2, the Montgomery–Vaughan diagonal bound of Proposition 5.4 may be repla...

## Key Quantitative Bounds (10)

- **`at least 85.8%`** `[arxiv-2608.13637.pdf ¶53]` — ...argument applied to ξ′ shows unconditionally that at least 85.8% of the zeros of ξ′ are simple and on the critical line (Remark 7.1), the p...
- **`79.874%`** `[arxiv-2608.13637.pdf ¶53]` — ...hypothesis; the previous unconditional value was 79.874% [Con89]. Averaging over primitive Dirichlet characters with smooth modulus...
- **`100%`** `[arxiv-2608.13637.pdf ¶840]` — ...he ceiling of any argument of the present kind is 100%. The restriction L ≍ log T (equivalently X ≤ T) comes from Proposition 5.4...
- **`≤ 0.68182`** `[arxiv-2608.13637.pdf ¶856]` — ...the exact rational recorded there (rounded up, p0 ≤ 0.6818287): configuration-wise validity of the certificate gives EL[p] ≤ EL[Ns0/N]...
- **`≤ 0.82395`** `[arxiv-2608.13637.pdf ¶861]` — ...|256S(j) − j| ≤ 3 · 10−40, the edge bound |D(1)| ≤ 0.82395317 and its sign, and the analytic stability inequality with its constant....
- **`≥ 0.85082`** `[arxiv-2608.13637.pdf ¶865]` — ...BHB13]’s Ns/N ≥ 1927 on RH this gives liminf Nd/N ≥ 0.85082... (cf. 0.8477 on RH [CGdL20]). More generally, if Montgomery’s form facto...
- **`at least 79.874%`** `[arxiv-2608.13637.pdf ¶876]` — ...are: unconditionally, Conrey [Con89] proved that at least 79.874% of the zeros of ξ′ are simple and on the critical line; assuming RH, Farme...
- **`> 85.84%`** `[arxiv-2608.13637.pdf ¶876]` — ...H, Farmer, Gonek and Lee [FGL14, Cor. 1.3] obtain > 85.84% simple by Montgomery’s method, and Chirre, Gon¸calves and de Laat [CGdL20,...
- **`85.838%`** `[arxiv-2608.13637.pdf ¶876]` — ...simple, 0.9412 distinct. The flat-window constant 85.838% is thus Farmer–Gonek–Lee’s RH-conditional constant with RH removed; the qu...
- **`86.864%`** `[arxiv-2608.13637.pdf ¶876]` — ...al constant with RH removed; the quartic window’s 86.864% exceeds it and remains below the RH-conditional 0.8825. Note that for zero...

## Concepts & Integrity

- **Themes:** `zero` (55) · `line` (41) · `theorem` (35) · `function` (34) · `pair` (31) · `log` (28) · `riemann` (27) · `zeta` (26)
- **Concept links:** law <-> finite · inertia <-> compression · inertia <-> needed · inertia <-> ordinate · sylvester <-> trace
- **Integrity:** 198 dup stripped · 0 draft conflicts · 0 numeric conflicts · 0 secrets held · 0 hidden warnings

---
Answer only from these documents, cite each claim as [file ¶n], and say plainly if the answer is not in them.
Question: how does Sylvester's law of inertia avoid assuming RH?
