package cn.v7soft.admin.controller;

import cn.v7soft.admin.controller.req.QueryThirdPartyWebsiteRequest;
import cn.v7soft.admin.service.IThirdPartyWebsiteService;
import cn.v7soft.dao.entities.primary.ThirdPartyWebsite;
import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Path;
import jakarta.persistence.criteria.Root;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ThirdPartyWebsiteControllerQueryTest {
    private final ThirdPartyWebsiteController controller = new ThirdPartyWebsiteController(mock(IThirdPartyWebsiteService.class));

    @Test
    void pageQueryMatchesPartOfTrimmedHandle() {
        QueryThirdPartyWebsiteRequest request = new QueryThirdPartyWebsiteRequest();
        request.setHandle("  example-store  ");
        Root<ThirdPartyWebsite> root = mock();
        Path<Character> handlePath = mock();
        Expression<String> handleText = mock();
        CriteriaBuilder criteriaBuilder = mock(CriteriaBuilder.class);
        when(root.<Character>get("handle")).thenReturn(handlePath);
        when(criteriaBuilder.toString(handlePath)).thenReturn(handleText);

        controller.convertQueryPageRequest(request).toPredicate(root, null, criteriaBuilder);

        verify(criteriaBuilder).like(handleText, "%example-store%");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "  ")
    void pageQueryIgnoresBlankHandle(String handle) {
        QueryThirdPartyWebsiteRequest request = new QueryThirdPartyWebsiteRequest();
        request.setHandle(handle);

        assertTrue(controller.convertQueryPageRequest(request).isEmpty());
    }
}
