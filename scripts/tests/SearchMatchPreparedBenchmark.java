package fr.neamar.kiss.searcher;

import java.util.Locale;
import java.util.Random;
import java.util.Arrays;

/** Standalone reference/ranking comparison and warmed performance test; no Android stubs. */
public final class SearchMatchPreparedBenchmark {
    private static volatile long blackhole;
    // Exact v3.30.244 implementation, retained here as an independent oracle.
    static int baseline(String q, String name, String candidate) {
        if (q.isEmpty()) return 0;
        if (name.equals(q)) return 5;
        String words = " " + name + " ";
        if (words.contains(" " + q + " ")) return 4;
        boolean allNameWords = true;
        for (String token : q.split(" ")) {
            if (!words.contains(" " + token + " ")) { allNameWords = false; break; }
        }
        if (allNameWords) return 4;
        if (name.startsWith(q) || words.contains(" " + q)) return 3;
        if (q.length() < 2) return 0;
        if (candidate.contains(q)) return 2;
        boolean any = false, all = true;
        for (String token : q.split(" ")) {
            if (token.isEmpty()) continue;
            if (candidate.contains(token)) any = true; else all = false;
        }
        return all && any ? 2 : any ? 1 : 0;
    }

    private static final String[] WORDS = {"apps","setting","settings","network","whatsapp",
            "lily","bluetooth","battery","home","theatre","tv","android","remote","wifi",
            "samsung","сеть","wi","fi","音楽","école","mail","photo","file","calculator","camera"};
    private static String label(Random random, int count) {
        StringBuilder text = new StringBuilder();
        for (int i=0;i<count;i++) {
            if (i>0) text.append(' ');
            text.append(WORDS[random.nextInt(WORDS.length)]);
        }
        return text.toString();
    }
    private static long scan(boolean optimized,String[] names,String[] candidates,String[] queries,int reps) {
        long sum=0; long start=System.nanoTime();
        for(int r=0;r<reps;r++) {
            for(String q:queries) {
                SearchMatchQuality.Prepared prepared=optimized?SearchMatchQuality.prepare(q):null;
                for(int j=0;j<names.length;j++) {
                    sum+=optimized?prepared.rank(names[j],candidates[j]):baseline(q,names[j],candidates[j]);
                }
            }
        }
        blackhole=sum;
        return System.nanoTime()-start;
    }
    public static void main(String[] args) {
        Random rng=new Random(245L);
        String[] names=new String[50000], candidates=new String[names.length];
        for(int i=0;i<names.length;i++) {
            names[i]=label(rng,1+rng.nextInt(5));
            candidates[i]=names[i]+" "+label(rng,rng.nextInt(5));
        }
        String[] queries={"s","sa","sam","samsung","samsung smart","apps","setting apps",
                "wi fi","tv remote","сеть","音","école","missing",""};
        long comparisons=0;
        for(String q:queries) {
            SearchMatchQuality.Prepared prepared=SearchMatchQuality.prepare(q);
            for(int i=0;i<names.length;i++) {
                int oldRank=baseline(q,names[i],candidates[i]);
                int updated=prepared.rank(names[i],candidates[i]);
                if(oldRank!=updated) throw new AssertionError(q+" / "+names[i]+" expected "+oldRank+" got "+updated);
                comparisons++;
            }
        }
        for(int i=0;i<100000;i++) {
            String name=label(rng,rng.nextInt(5)), candidate=name+" "+label(rng,rng.nextInt(4));
            String query=label(rng,rng.nextInt(4));
            if(i%4==0&&!query.isEmpty()) query=query.substring(0,1+rng.nextInt(query.length()));
            query=SearchMatchQuality.normalize(query);
            if(baseline(query,name,candidate)!=SearchMatchQuality.prepare(query).rank(name,candidate)) throw new AssertionError(query+" / "+name);
            comparisons++;
        }
        System.out.println("PASS: "+comparisons+" identical lexical tiers (normalization, partial, multilingual, exact)");
        for(int count:new int[]{1000,50000}) {
            String[] ns=Arrays.copyOf(names,count), cs=Arrays.copyOf(candidates,count);
            int reps=count==1000?16:1;
            for(int warm=0;warm<4;warm++) { scan(false,ns,cs,queries,reps); scan(true,ns,cs,queries,reps); }
            long[] old=new long[7], opt=new long[7];
            for(int trial=0;trial<old.length;trial++) {
                if(trial%2==0){old[trial]=scan(false,ns,cs,queries,reps); long expected=blackhole;
                    opt[trial]=scan(true,ns,cs,queries,reps); if(blackhole!=expected) throw new AssertionError();}
                else {opt[trial]=scan(true,ns,cs,queries,reps); long expected=blackhole;
                    old[trial]=scan(false,ns,cs,queries,reps); if(blackhole!=expected) throw new AssertionError();}
            }
            Arrays.sort(old);Arrays.sort(opt);
            double before=old[3]/1e6/(reps*queries.length),after=opt[3]/1e6/(reps*queries.length);
            System.out.printf(Locale.ROOT,"%d saved rows: per-key lexical pass %.3f ms -> %.3f ms (%.2fx)%n",
                    count,before,after,before/after);
        }
    }
}
