Java 25.0.4, 18 cores, max heap 2048 MB

## Suffix array construction (median ms)
| input | n | prefix doubling | naive sort | ratio |
|---|---:|---:|---:|---:|
| random-26 | 10,000 | 0.8 | 1.6 | 2.0x |
| random-26 | 100,000 | 4.2 | 17.2 | 4.1x |
| random-26 | 1,000,000 | 51.7 | 220.0 | 4.3x |
| random-26 | 4,000,000 | 260.5 | (skipped: too slow) | |
| a^n | 2,000 | 0.1 | 1.0 | 8.3x |
| a^n | 8,000 | 0.5 | 14.8 | 29.1x |
| a^n | 32,000 | 2.0 | 234.4 | 115.3x |
| a^n | 1,000,000 | 76.6 | (skipped: too slow) | |
| a^n | 4,000,000 | 314.9 | (skipped: too slow) | |

## LCP (Kasai) scaling on a^n, the input that exposes quadratic behaviour
| n | median ms | time(n)/time(n/2) |
|---:|---:|---:|
| 500,000 | 1.4 |  |
| 1,000,000 | 2.1 | 1.52 |
| 2,000,000 | 4.4 | 2.13 |
| 4,000,000 | 9.3 | 2.11 |

## Phrase search, 200 queries of length 8 (median ms for all queries)
| n | suffix array | KMP scan | speedup |
|---:|---:|---:|---:|
| 100,000 | 0.04 | 44.6 | 1016x |
| 1,000,000 | 0.04 | 448.1 | 12318x |
| 4,000,000 | 0.04 | 1794.3 | 47635x |

## Bloom filter (p = 1%) vs HashSet
| n | bloom bytes | hashset bytes (approx) | memory ratio | measured FPR | theory FPR |
|---:|---:|---:|---:|---:|---:|
| 10,000 | 11,984 | 622,640 | 52.0x | 0.0100 | 0.0100 |
| 100,000 | 119,816 | 7,700,272 | 64.3x | 0.0100 | 0.0100 |
| 1,000,000 | 1,198,136 | 65,809,968 | 54.9x | 0.0102 | 0.0100 |

## Near-duplicate detection: MinHash + LSH vs pairwise exact Jaccard (median ms)
| paragraphs | MinHash LSH | pairwise exact | speedup | pairs found |
|---:|---:|---:|---:|---:|
| 500 | 2.4 | 24.3 | 10.2x | 25 / 25 |
| 2,000 | 9.2 | 359.3 | 39.0x | 101 / 101 |
| 6,000 | 25.9 | 3161.6 | 121.8x | 307 / 307 |

## Autocomplete, 1,000 prefix queries, top 10 (median ms for all queries)
| words | trie (best-first) | scan + sort | speedup |
|---:|---:|---:|---:|
| 10,000 | 4.07 | 21.2 | 5x |
| 100,000 | 4.88 | 334.4 | 68x |
| 1,000,000 | 14.42 | 10600.7 | 735x |

## Autocomplete compression: RadixTrie vs plain Trie
| words | radix nodes | radix bytes | trie bytes | memory saved | radix ms | trie ms |
|---:|---:|---:|---:|---:|---:|---:|
| 10,000 | 12,704 | 2,200,144 | 9,750,512 | 4.43x | 1.42 | 4.00 |
| 100,000 | 127,399 | 22,009,664 | 88,101,776 | 4.00x | 3.51 | 6.09 |
| 500,000 | 659,521 | 113,854,176 | 405,990,688 | 3.57x | 8.08 | 11.11 |

## Budgeted coverage: lazy greedy vs plain greedy (median ms)
| passages | lazy | plain | speedup | picks |
|---:|---:|---:|---:|---:|
| 1,000 | 0.8 | 5.8 | 7x | 185 |
| 4,000 | 3.1 | 105.6 | 34x | 731 |
| 16,000 | 15.9 | 1926.9 | 122x | 2,864 |

## Budgeted coverage: result / true optimum on 500 exactly-solved instances (16 passages each)
| proven lower bound | worst seen | 5th percentile | median | mean | exactly optimal |
|---:|---:|---:|---:|---:|---:|
| 0.316 | 0.816 | 0.920 | 1.000 | 0.979 | 260 of 500 |

## Budgeted coverage: precise (0.632 bound) vs fast greedy (0.316 bound) on 100 instances (16 sets)
| method | guarantee | worst | mean | exact optimal | total ms |
|---|---:|---:|---:|---:|---:|
| fast greedy | 0.316 | 0.829 | 0.9790 | 51 / 100 | 0.29 |
| precise (<=3 seeds) | 0.632 | 1.000 | 1.0000 | 100 / 100 | 29.63 |

## Word diff: Myers O((N+M)D) vs LCS dynamic programming O(NM) (median ms)
| texts | N words | edits D | Myers | LCS table | speedup |
|---|---:|---:|---:|---:|---:|
| similar | 2,000 | 20 | 0.04 | 3.42 | 88x faster |
| similar | 8,000 | 80 | 0.21 | 17.74 | 84x faster |
| similar | 32,000 | 316 | 0.52 | 291.82 | 563x faster |
| unrelated | 500 | 976 | 3.67 | 0.07 | 52x slower |
| unrelated | 1,000 | 1,950 | 6.76 | 0.26 | 26x slower |
| unrelated | 2,000 | 3,896 | 26.01 | 1.08 | 24x slower |

## PDF to Markdown (median ms)
| pages | file KB | convert | per page |
|---:|---:|---:|---:|
| 10 | 8 | 4.0 | 0.40 |
| 100 | 86 | 13.8 | 0.14 |
| 1,000 | 868 | 117.6 | 0.12 |


CSV
experiment,input,n,method,median_ms
sa,random-26,10000,prefix-doubling,0.802
sa,random-26,10000,naive-sort,1.635
sa,random-26,100000,prefix-doubling,4.188
sa,random-26,100000,naive-sort,17.168
sa,random-26,1000000,prefix-doubling,51.653
sa,random-26,1000000,naive-sort,219.976
sa,random-26,4000000,prefix-doubling,260.533
sa,a^n,2000,prefix-doubling,0.115
sa,a^n,2000,naive-sort,0.952
sa,a^n,8000,prefix-doubling,0.511
sa,a^n,8000,naive-sort,14.846
sa,a^n,32000,prefix-doubling,2.032
sa,a^n,32000,naive-sort,234.394
sa,a^n,1000000,prefix-doubling,76.554
sa,a^n,4000000,prefix-doubling,314.879
lcp,a^n,500000,kasai,1.369
lcp,a^n,1000000,kasai,2.075
lcp,a^n,2000000,kasai,4.409
lcp,a^n,4000000,kasai,9.304
search,random-4,100000,suffix-array,0.044
search,random-4,100000,kmp-scan,44.644
search,random-4,1000000,suffix-array,0.036
search,random-4,1000000,kmp-scan,448.060
search,random-4,4000000,suffix-array,0.038
search,random-4,4000000,kmp-scan,1794.269
bloom-memory,longs,10000,bloom,11984
bloom-memory,longs,10000,hashset,622640
bloom-memory,longs,100000,bloom,119816
bloom-memory,longs,100000,hashset,7700272
bloom-memory,longs,1000000,bloom,1198136
bloom-memory,longs,1000000,hashset,65809968
minhash,near-dups,500,minhash-lsh,2.384
minhash,near-dups,500,pairwise-exact,24.287
minhash,near-dups,2000,minhash-lsh,9.211
minhash,near-dups,2000,pairwise-exact,359.332
minhash,near-dups,6000,minhash-lsh,25.947
minhash,near-dups,6000,pairwise-exact,3161.570
autocomplete,random-words,10000,trie,4.066
autocomplete,random-words,10000,scan-sort,21.164
autocomplete,random-words,100000,trie,4.884
autocomplete,random-words,100000,scan-sort,334.430
autocomplete,random-words,1000000,trie,14.419
autocomplete,random-words,1000000,scan-sort,10600.654
radix-trie,random-words,10000,radix-trie,1.424
radix-trie,random-words,10000,plain-trie,4.000
radix-trie,random-words,100000,radix-trie,3.515
radix-trie,random-words,100000,plain-trie,6.092
radix-trie,random-words,500000,radix-trie,8.083
radix-trie,random-words,500000,plain-trie,11.112
coverage,random,1000,lazy-greedy,0.840
coverage,random,1000,plain-greedy,5.816
coverage,random,4000,lazy-greedy,3.070
coverage,random,4000,plain-greedy,105.556
coverage,random,16000,lazy-greedy,15.857
coverage,random,16000,plain-greedy,1926.938
coverage-quality,random-16,500,worst-ratio,0.8161
diff,similar,2000,myers,0.039
diff,similar,2000,lcs-table,3.417
diff,similar,8000,myers,0.212
diff,similar,8000,lcs-table,17.742
diff,similar,32000,myers,0.519
diff,similar,32000,lcs-table,291.820
diff,unrelated,500,myers,3.674
diff,unrelated,500,lcs-table,0.070
diff,unrelated,1000,myers,6.758
diff,unrelated,1000,lcs-table,0.257
diff,unrelated,2000,myers,26.011
diff,unrelated,2000,lcs-table,1.081
pdf,generated,10,convert,4.048
pdf,generated,100,convert,13.801
pdf,generated,1000,convert,117.613

