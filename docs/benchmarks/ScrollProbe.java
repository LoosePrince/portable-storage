import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;

public class ScrollProbe {
    static final int W=Compare.W;
    static final int N=Compare.N;
    static final int R=2000;
    static final int[][] path=new int[2][R];
    static final long[][] expected=new long[2][R];
    static final class Window {
        final Compare.MV db;
        final boolean reuse;
        final long[][] keys=new long[2][W];
        final byte[][][] bytes=new byte[2][W][];
        int active, start=-2*W, reads;
        Window(Compare.MV db, boolean reuse){this.db=db; this.reuse=reuse;}
        long read(int rank){
            int prev=active; active=1-active;
            db.memQ.window(rank,keys[active]);
            long sum=0;
            for(int i=0;i<W;i++) {
                long k=keys[active][i]; int j=rank-start+i;
                if(reuse && j>=0 && j<W && keys[prev][j]==k) {
                    bytes[active][i]=bytes[prev][j];
                } else {
                    bytes[active][i]=db.body.get(k&Compare.MASK); reads++;
                }
                sum=Compare.fold(sum,k,bytes[active][i]);
            }
            start=rank; return sum;
        }
    }
    public static void main(String[] args) throws Exception {
        try(var mv=new Compare.MV(Path.of(args[0]))) {
            mv.prepare(); Random rng=new Random(263);
            for(int i=0;i<R;i++) {
                path[0][i]=900000+i*9;
                path[1][i]=900000+9*rng.nextInt((N-900000-W)/9);
            }
            long[] keys=new long[W];
            for(int kind=0;kind<2;kind++)for(int r=0;r<R;r++) {
                mv.memQ.window(path[kind][r],keys); long h=0;
                for(long k:keys) {
                    byte[] data=Compare.payload((int)(k&Compare.MASK));
                    h=Compare.fold(h,k,data);
                }
                expected[kind][r]=h;
            }
            for(int seq=0;seq<2;seq++) {
                final int kind=seq;
                for(boolean reuse:new boolean[]{false,true,true,false}) {
                    Window w=new Window(mv,reuse);
                    for(int r=0;r<400;r++) w.read(path[kind][r]);
                    w.read(path[kind][0]); w.read(100); w.read(10000);
                    w.read(900000-9); w.reads=0;
                    Compare.test((seq==0?"scroll":"jump")+(reuse?" reuse":" baseline"),R,r->{
                        long hash=w.read(path[kind][r]); Compare.check(hash==expected[kind][r]);return hash;
                    });
                    System.out.println("Lookups per window "+w.reads/(double)R);
                }
            }
        }
    }
}
