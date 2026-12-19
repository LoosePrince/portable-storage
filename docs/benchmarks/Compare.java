import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.h2.mvstore.*;
import org.h2.mvstore.type.*;

// Java 25 probe. Test-only packing permits 1,000,000 rows and small generated values.
public class Compare {
    static final int N = 1_000_000, W = 54, B = 64, STEP = 512;
    static final int SHIFT = 20, MASK = (1 << SHIFT) - 1;
    static final boolean MEMORY = Boolean.getBoolean("memory");
    static final int PASSIVE_EVERY = Integer.getInteger("period", 0);
    static final int MV_SPLIT = Integer.getInteger("split", 0);
    static final boolean BG = Boolean.getBoolean("background");
    static final com.sun.management.ThreadMXBean VM = (com.sun.management.ThreadMXBean)java.lang.management.ManagementFactory.getThreadMXBean();
    static long checkNs; static int checks;
    static long key(long value, int v) { return value << SHIFT | v; }
    static int qty(int v) { return (v * 37L % 113) < 60 ? 1 : 1 + ((v * 48271 >>> 10) & 63); }
    static int stamp(int v) { return v / 64; }
    static byte[] payload(int v) {
        byte[] data = new byte[160];
        for (int i = 0; i < data.length; i++) data[i] = (byte)(v * 17 + i * 11 + (v >>> (i % 20)));
        return data;
    }
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    static long fold(long h, long k, byte[] data) {
        if (data != null) { check(data.length == 160); h = 31*h + Arrays.hashCode(data); }
        return 31*h + k;
    }
    interface Engine extends AutoCloseable {
        void load() throws Exception;
        void prepare() throws Exception;
        long get(int v) throws Exception;
        long page(int rank, boolean full) throws Exception;
        void write(int[] ids, int clock) throws Exception;
        void verify(long[] q, long[] t) throws Exception;
    }
    static final class Directory {
        final long[] start = new long[(N+STEP-1)/STEP];
        final int[] tree = new int[start.length+1];
        void change(long k, int delta) {
            int i=Arrays.binarySearch(start,k); i=i<0 ? -i-1 : i+1;
            check(i>0);
            for (;i<tree.length;i+=i&-i) tree[i]+=delta;
        }
        int offset;
        long locate(int rank) {
            int i=0;
            for (int step=Integer.highestOneBit(start.length);step>0;step>>=1) {
                int j=i+step;
                if (j<tree.length && tree[j]<=rank) { rank-=tree[j]; i=j; }
            }
            offset=rank; return start[i];
        }
    }
    // Single-threaded, disposable, active-warehouse index. Page sizes and packed longs are fixture choices.
    static final class RankIndex {
        static final int CAP=STEP+STEP/2;
        static final class Page { long[] a=new long[CAP]; int n; }
        final ArrayList<Page> pages=new ArrayList<>();
        int[] tree;
        RankIndex(long[] sorted) {
            Arrays.sort(sorted);
            for (int i=0;i<sorted.length;i+=STEP) {
                Page b=new Page(); b.n=Math.min(STEP,sorted.length-i); System.arraycopy(sorted,i,b.a,0,b.n); pages.add(b);
            }
            rebuild();
        }
        void rebuild() {
            tree=new int[pages.size()+1];
            for (int i=0;i<pages.size();i++) delta(i,pages.get(i).n);
        }
        void delta(int k,int amount) { for(int i=k+1;i<tree.length;i+=i&-i) tree[i]+=amount; }
        int pageFor(long key) {
            int lo=0,hi=pages.size();
            while (lo+1<hi) {
                int mid=(lo+hi)>>>1;
                if(pages.get(mid).a[0]<=key) lo=mid; else hi=mid;
            }
            return lo;
        }
        void move(long prev,long next) {
            int i=pageFor(prev); Page b=pages.get(i); int pos=Arrays.binarySearch(b.a,0,b.n,prev); check(pos>=0);
            System.arraycopy(b.a,pos+1,b.a,pos,--b.n-pos);
            if (b.n==0) {pages.remove(i);rebuild();} else delta(i,-1);
            i=pageFor(next); b=pages.get(i);
            if (b.n==CAP) {
                Page half=new Page(); b.n=half.n=CAP/2; System.arraycopy(b.a,b.n,half.a,0,half.n);
                pages.add(i+1,half); rebuild();
                if (next>=half.a[0]) {i++; b=half;}
            }
            pos=~Arrays.binarySearch(b.a,0,b.n,next); check(pos>=0);
            System.arraycopy(b.a,pos,b.a,pos+1,b.n-pos); b.a[pos]=next; b.n++; delta(i,1);
        }
        void window(int rank,long[] out) {
            int i=0;
            for (int step=Integer.highestOneBit(tree.length-1);step!=0;step>>=1) {
                int j=i+step; if(j<tree.length && tree[j]<=rank) {rank-=tree[j];i=j;}
            }
            for(int done=0;done<out.length;) {
                Page b=pages.get(i++); int take=Math.min(b.n-rank,out.length-done);
                System.arraycopy(b.a,rank,out,done,take); rank=0; done+=take;
            }
        }
        void verify(long[] expected) {
            int i=0;
            for(Page b:pages) for(int j=0;j<b.n;j++) check(b.a[j]==expected[i++]);
            check(i==expected.length);
        }
    }
    static final class SQL implements Engine {
        final Connection db;
        final Directory dir = new Directory();
        final Path path;
        Connection maintenance;
        java.util.concurrent.ExecutorService checkpointer;
        java.util.concurrent.Future<?> scheduled;
        long maxWal;
        int bgCount;
        void runCheckpoint() throws Exception {
            try(var s=maintenance.createStatement(); var r=s.executeQuery("pragma wal_checkpoint(passive)")) {
                check(r.next() && r.getInt(1)==0);
                bgCount++;
            }
        }
        void drain() throws Exception {
            if(maintenance==null)return;
            if(scheduled!=null)scheduled.get();
            try(var s=maintenance.createStatement();var r=s.executeQuery("pragma wal_checkpoint(passive)")) {
                check(r.next() && r.getInt(1)==0 && r.getInt(2)==r.getInt(3));
            }
            System.out.printf(Locale.ROOT,"background completed %d + final check, max sampled WAL %.2f MiB%n",bgCount,maxWal/1048576.0);
            maxWal=0; bgCount=0;
        }
        PreparedStatement point, put, keys, full;
        RankIndex memQ,memT;
        final long[] selected=new long[W];
        SQL(Path p) throws Exception {
            path=p;
            Class.forName("org.sqlite.JDBC");
            db = DriverManager.getConnection("jdbc:sqlite:" + p.toAbsolutePath());
            try (Statement s=db.createStatement()) {
                s.execute("PRAGMA journal_mode=WAL"); s.execute("PRAGMA synchronous=FULL");
                s.execute("PRAGMA cache_size=-32768"); s.execute("PRAGMA mmap_size=0");
                boolean loaded=Files.size(p)>4096;
                s.execute("PRAGMA wal_autocheckpoint="+(((BG || PASSIVE_EVERY!=0) && loaded)?0:1000));
                if (BG && loaded) {
                    maintenance=DriverManager.getConnection("jdbc:sqlite:"+p.toAbsolutePath());
                    try (var m=maintenance.createStatement()) {
                        m.execute("pragma synchronous=FULL"); m.execute("pragma cache_size=-1024"); m.execute("pragma wal_autocheckpoint=0");
                        s.execute("pragma cache_size=-31744");
                    }
                    checkpointer=java.util.concurrent.Executors.newSingleThreadExecutor();
                }
            }
        }
        public void load() throws Exception {
            try (Statement s=db.createStatement()) {
                try (ResultSet r=s.executeQuery("select sqlite_version()")) { r.next(); System.out.println("SQLite " + r.getString(1)); }
                s.execute("CREATE TABLE stock(v INTEGER PRIMARY KEY,qk INTEGER NOT NULL,tk INTEGER NOT NULL)");
                s.execute("CREATE TABLE body(v INTEGER PRIMARY KEY,data BLOB NOT NULL)");
                db.setAutoCommit(false);
                try (var a=db.prepareStatement("insert into stock values(?,?,?)"); var b=db.prepareStatement("insert into body values(?,?)")) {
                    for (int v=0;v<N;v++) {
                        a.setInt(1,v); a.setLong(2,key(qty(v),v)); a.setLong(3,key(stamp(v),v)); a.addBatch();
                        b.setInt(1,v); b.setBytes(2,payload(v)); b.addBatch();
                        if (v%10000==9999) { a.executeBatch(); b.executeBatch(); db.commit(); }
                    }
                }
                if(!MEMORY) {s.execute("create index byq on stock(qk)"); s.execute("create index byt on stock(tk)");}
                db.commit(); db.setAutoCommit(true);
            }
        }
        public void prepare() throws Exception {
            if(MEMORY) {
                long[] q=new long[N],t=new long[N];
                try(var s=db.createStatement();var r=s.executeQuery("select qk,tk from stock")) {
                    for (int i=0;i<N;i++) {check(r.next());q[i]=r.getLong(1);t[i]=r.getLong(2);}
                    check(!r.next());
                }
                memQ=new RankIndex(q);memT=new RankIndex(t);
            } else try (var s=db.createStatement(); var r=s.executeQuery("select qk from stock order by qk")) {
                int i=0;
                while (r.next()) { if (i%STEP==0) dir.start[i/STEP]=r.getLong(1); i++; }
                check(i==N); dir.start[0]=0;
                for (int k=0;k<dir.start.length;k++) dir.change(dir.start[k],Math.min(STEP,N-k*STEP));
            }
            point=db.prepareStatement("select qk,tk from stock where v=?");
            put=db.prepareStatement("update stock set qk=?,tk=? where v=?");
            if (MEMORY) {
                StringJoiner values=new StringJoiner(",");
                for (int i=0;i<W;i++) values.add("("+i+",?)");
                full=db.prepareStatement("with req(pos,id) as (values "+values+") select pos,data from req cross join body where v=id order by pos");
                return;
            }
            String from=" from stock where qk>=? order by qk limit "+W+" offset ?";
            keys=db.prepareStatement("select qk"+from);
            full=db.prepareStatement("select qk,(select data from body where body.v=stock.v)"+from);
        }
        public long get(int v) throws Exception {
            point.setInt(1,v);
            try (var r=point.executeQuery()) { check(r.next()); return (r.getLong(2) & ~(long)MASK) | (r.getLong(1) >>> SHIFT); }
        }
        public long page(int rank, boolean payload) throws Exception {
            if (MEMORY) {
                memQ.window(rank,selected); long result=0;
                if(!payload) {for(long k:selected)result=fold(result,k,null); return result;}
                for(int i=0;i<W;i++) full.setInt(i+1,(int)(selected[i]&MASK));
                try(var r=full.executeQuery()) {
                    for (int i=0;i<W;i++) {check(r.next() && r.getInt(1)==i); result=fold(result,selected[i],r.getBytes(2));}
                }
                return result;
            }
            var ps=payload?full:keys; ps.setLong(1,dir.locate(rank)); ps.setInt(2,dir.offset);
            long h=0; int n=0;
            try (var r=ps.executeQuery()) {
                while (r.next()) { h=fold(h,r.getLong(1),payload?r.getBytes(2):null); n++; }
            }
            check(n==W); return h;
        }
        public void write(int[] ids, int clock) throws Exception {
            db.setAutoCommit(false);
            for (int v:ids) {
                long state=get(v), old=key(state&MASK,v), next=old+(1L<<SHIFT);
                put.setLong(1,next); put.setLong(2,key(clock,v)); put.setInt(3,v);
                check(put.executeUpdate()==1);
                if(MEMORY) {memQ.move(old,next); memT.move(key(state>>>SHIFT,v),key(clock,v));}
                else {dir.change(old,-1); dir.change(next,1);}
            }
            db.setAutoCommit(true);
            if (BG && (clock-100000+1)%10==0) {
                maxWal=Math.max(maxWal,Files.size(Path.of(path.toString()+"-wal")));
                if(scheduled==null || scheduled.isDone()) {
                    if(scheduled!=null) scheduled.get();
                    scheduled=checkpointer.submit(()->{runCheckpoint(); return null;});
                }
            }
            if (PASSIVE_EVERY>0 && (clock-100000+1)%PASSIVE_EVERY==0) {
                long start=System.nanoTime();
                try (var s=db.createStatement();var r=s.executeQuery("PRAGMA wal_checkpoint(PASSIVE)")) {
                    check(r.next() && r.getInt(1)==0 && r.getInt(2)==r.getInt(3));
                }
                checkNs+=System.nanoTime()-start; checks++;
            }
        }
        public void verify(long[] q,long[] t) throws Exception {
            if(MEMORY) {memQ.verify(q);memT.verify(t);return;}
            checkOrder("qk",q); checkOrder("tk",t);
        }
        void checkOrder(String col,long[] expected) throws Exception {
            try (var s=db.createStatement(); var r=s.executeQuery("select "+col+" from stock order by "+col)) {
                for (long val:expected) check(r.next() && r.getLong(1)==val);
                check(!r.next());
            }
        }
        public void close() throws Exception {
            if(checkpointer!=null) {checkpointer.close(); maintenance.close();}
            db.close();
        }
    }
    static final class MV implements Engine {
        final MVStore db;
        final MVMap<Long,Long> stock, byq, byt;
        final MVMap<Long,byte[]> body;
        RankIndex memQ,memT;
        final long[] selected=new long[W];
        MV(Path p) {
            var builder=new MVStore.Builder().fileName(p.toString()).cacheSize(32).autoCommitDisabled();
            if (MV_SPLIT != 0) builder.pageSplitSize(MV_SPLIT);
            db=builder.open();
            stock=map("stock"); byq=map("byq"); byt=map("byt");
            body=db.openMap("body",new MVMap.Builder<Long,byte[]>().keyType(LongDataType.INSTANCE).valueType(ByteArrayDataType.INSTANCE));
        }
        MVMap<Long,Long> map(String name) {
            return db.openMap(name,new MVMap.Builder<Long,Long>().keyType(LongDataType.INSTANCE).valueType(LongDataType.INSTANCE));
        }
        void sync() { db.commit(); db.sync(); }
        public void load() {
            System.out.println("MVStore " + MVStore.class.getPackage().getImplementationVersion()+" split="+db.getMaxPageSize()+" keys="+db.getKeysPerPage());
            long[] order=new long[N];
            for (int v=0;v<N;v++) {
                stock.append((long)v,key(stamp(v),qty(v))); body.append((long)v,payload(v));
                order[v]=key(qty(v),v); if (v%10000==9999) sync();
            }
            if(MEMORY) return;
            Arrays.sort(order);
            for (int i=0;i<N;i++) {
                byq.append(order[i],order[i]&MASK); byt.append(key(stamp(i),i),(long)i);
                if (i%100000==99999) sync();
            }
        }
        public void prepare() {
            check(stock.size()==N && body.size()==N);
            if (!MEMORY) {check(byq.size()==N && byt.size()==N);return;}
            long[] q=new long[N],t=new long[N]; var c=stock.cursor(null);
            for(int i=0;i<N;i++){check(c.next()==i); long val=c.getValue(); q[i]=key(val&MASK,i); t[i]=key(val>>>SHIFT,i);}
            memQ=new RankIndex(q);memT=new RankIndex(t);
        }
        public long get(int v) { return stock.get((long)v); }
        public long page(int rank,boolean payload) {
            if(MEMORY) {
                long hash=0; memQ.window(rank,selected);
                for(long k:selected)hash=fold(hash,k,payload?body.get(k&MASK):null);
                return hash;
            }
            var c=byq.cursor(byq.getKey(rank)); long h=0;
            for (int i=0;i<W;i++) { long k=c.next(); h=fold(h,k,payload?body.get(k&MASK):null); }
            return h;
        }
        public void write(int[] ids,int clock) {
            for (int v:ids) {
                long old=get(v), q=old&MASK;
                if(MEMORY) {
                    memQ.move(key(q,v),key(q+1,v)); memT.move(key(old>>>SHIFT,v),key(clock,v));
                } else {
                    check(byq.remove(key(q,v))==v); check(byt.remove(key(old>>>SHIFT,v))==v);
                    byq.put(key(q+1,v),(long)v); byt.put(key(clock,v),(long)v);
                }
                stock.put((long)v,key(clock,(int)q+1));
            }
            sync();
        }
        public void verify(long[] q,long[] t) {
            if(MEMORY) {memQ.verify(q);memT.verify(t);return;}
            var a=byq.cursor(null); var b=byt.cursor(null);
            for (int i=0;i<N;i++) { check(a.next()==q[i]); check(b.next()==t[i]); }
            check(!a.hasNext() && !b.hasNext());
        }
        public void close() { db.close(); }
    }
    interface Task { long run(int i) throws Exception; }
    static void test(String name,int count,Task task) throws Exception {
        long[] times=new long[count]; long hash=0; long sum=0;
        long[] withoutCheckpoint=new long[count];
        checkNs=0; checks=0; long allocated=VM.getCurrentThreadAllocatedBytes();
        for (int i=0;i<count;i++) {
            long prev=checkNs;
            long t=System.nanoTime(); long result=task.run(i); times[i]=System.nanoTime()-t;
            hash=hash*31+result; sum+=times[i]; withoutCheckpoint[i]=times[i]-(checkNs-prev);
        }
        allocated=VM.getCurrentThreadAllocatedBytes()-allocated;
        if(checks>0) {Arrays.sort(withoutCheckpoint);System.out.printf(Locale.ROOT,"separate: passive n=%d mean=%.3f ms, p95 excl checkpoints=%.3f ms%n",checks,checkNs/1e6/checks,withoutCheckpoint[count*95/100-1]/1e6);}
        System.out.printf(Locale.ROOT,"%8d B/op ", allocated/count);
        Arrays.sort(times);
        System.out.printf(Locale.ROOT,"%-20s n=%6d avg=%8.4f p50=%8.4f p95=%8.4f p99=%8.4f max=%8.4f hash=%016x%n", name,count,sum/1e6/count,times[count/2-1]/1e6,times[count*95/100-1]/1e6,times[count*99/100-1]/1e6,times[count-1]/1e6,hash);
    }
    static Engine open(String kind, Path p) throws Exception { return kind.equals("sql")?new SQL(p):new MV(p); }
    static void report(String label,long t,Path p) throws Exception {
        System.out.printf(Locale.ROOT,"%s %.3fs %.2f MiB%n",label,(System.nanoTime()-t)/1e9,Files.size(p)/1048576.0);
    }
    static void windows(Engine e,int[] ranks) throws Exception {
        for(int i=0;i<100;i++) {e.page(ranks[i],false); e.page(ranks[i],true);}
        test("deep keys",500,i->e.page(ranks[i],false));
        test("deep full",500,i->e.page(ranks[i],true));
    }
    public static void main(String[] args) throws Exception {
        String kind=args[0]; check(kind.equals("sql") || kind.equals("mv"));
        Path p=Path.of(args[1]); check(!Files.exists(p));
        long begin=System.nanoTime();
        try (Engine e=open(kind,p)) {e.load();}
        report("load",begin,p);
        var rand=new Random(263);
        int[] ranks=rand.ints(500,900000,N-W+1).toArray(), points=rand.ints(20000,0,N).toArray();
        int[][] ids=new int[420][];
        for (int i=0;i<ids.length;i++) ids[i]=rand.ints(0,i<220?1024:N).distinct().limit(B).toArray();
        long phase=System.nanoTime();
        try (Engine e=open(kind,p)) {
            e.prepare(); report("reopen + prepare",phase,p);
            for (int i=0;i<5000;i++) e.get(points[i]);
            test("random id",points.length,i->e.get(points[i]));
            windows(e,ranks);
            for (int i=0;i<20;i++) e.write(ids[i],100000+i);
            if(e instanceof SQL sql)sql.drain();
            for(int run=0;run<2;run++) {
                int base=20+run*200;
                long start=System.nanoTime();
                test(run==0?"64 hot changes":"64 random changes",200,i->{e.write(ids[base+i],100000+base+i);return 0;});
                long finish=System.nanoTime();
                if(e instanceof SQL sql)sql.drain();
                long end=System.nanoTime();
                System.out.printf(Locale.ROOT,"wall time %.4f s incl. final drain %.4f s, %.1f rows/s%n",(end-start)/1e9,(end-finish)/1e9,200.0*B*1e9/(end-start));
            }
            windows(e,ranks);
            verifyAll(e,ids,new Random(222));
        }
        report("after writes + live verification",phase,p);
        try (Engine e=open(kind,p)) {
            e.prepare(); verifyAll(e,ids,rand);
        }
        System.out.println("Verified two million index keys and 128 windows live and again after reopen");
    }
    static void verifyAll(Engine e,int[][] ids,Random rand) throws Exception {
        long[] q=new long[N],t=new long[N];
        for (int v=0;v<N;v++) {q[v]=key(qty(v),v); t[v]=key(stamp(v),v);}
        for (int i=0;i<ids.length;i++) for (int v:ids[i]) {q[v]+=1L<<SHIFT;t[v]=key(100000+i,v);}
        Arrays.sort(q); Arrays.sort(t);
        e.verify(q,t);
        {
            for (int j=0;j<128;j++) {
                int start=switch(j) {case 0->0;case 1->N-W;case 2->STEP-1;default->rand.nextInt(N-W+1);};
                long h=0;
                for (int i=start;i<start+W;i++) h=fold(h,q[i],payload((int)(q[i]&MASK)));
                check(e.page(start,true)==h);
            }
        }
        System.out.println("Verified two million index keys and 128 windows");
    }
}
