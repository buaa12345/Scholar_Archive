package asap;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import org.apache.lucene.index.*;
import org.apache.lucene.search.IndexSearcher;

/** Count broad matches using the request thread and at most one shared helper. */
final class FacetSearch extends IndexSearcher {
    private static final Executor HELPER=new ThreadPoolExecutor(0,1,30,TimeUnit.SECONDS,
        new SynchronousQueue<>(),r->{
            var thread=new Thread(r,"archive-facets");
            thread.setDaemon(true);
            return thread;
        },new ThreadPoolExecutor.CallerRunsPolicy());

    FacetSearch(IndexReader reader){super(reader,HELPER);}

    @Override protected LeafSlice[] slices(List<LeafReaderContext> leaves){
        if(leaves.size()<2)return super.slices(leaves);
        // Contiguous slices preserve segment order for labels and bound temporary storage.
        long total=leaves.stream().mapToLong(ctx->ctx.reader().maxDoc()).sum();
        long left=0,best=Long.MAX_VALUE;
        int split=1;
        for(int i=1;i<leaves.size();i++){
            left+=leaves.get(i-1).reader().maxDoc();
            long distance=Math.abs(total-2*left);
            if(distance<best){split=i;best=distance;}
        }
        // Lucene sorts each slice in place.
        return new LeafSlice[]{new LeafSlice(new ArrayList<>(leaves.subList(0,split))),
            new LeafSlice(new ArrayList<>(leaves.subList(split,leaves.size())))};
    }
}
