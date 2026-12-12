package org.lareferencia.core.entity.workers;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.lareferencia.core.entity.domain.Entity;
import org.lareferencia.core.entity.indexing.service.EntityIndexingService;
import org.lareferencia.core.entity.repositories.jpa.EntityRepository;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EntityIndexingWorkerTest {
    @Test
    void provenanceSelectsOnlyMatchingEntitiesAcrossAllTypes() {
        var repository = mock(EntityRepository.class);
        var matching = List.of(new Entity(), new Entity());
        when(repository.findDistinctEntityByDirtyAndDeletedAndSourceEntities_Provenance_SourceOrderByIdAsc(
                eq(false), eq(false), eq("brc"), any())).thenReturn(new PageImpl<>(matching));
        when(repository.findDistinctEntityByDirtyAndDeletedOrderByIdAsc(eq(false), eq(false), any()))
                .thenReturn(Page.empty());

        var context = new EntityIndexingRunningContext("mapping.xml", "entityIndexerElastic");
        context.setProvenanceSource("brc");
        context.setFromPage(1);
        var worker = new EntityIndexingWorker();
        worker.entityRepository = repository;
        worker.indexingService = mock(EntityIndexingService.class);
        worker.setRunningContext(context);
        worker.preRun();

        assertEquals(matching, worker.entityPaginator.nextPage().getContent());
        verify(repository, never()).findDistinctEntityByDirtyAndDeletedOrderByIdAsc(any(), any(), any());
    }
}
