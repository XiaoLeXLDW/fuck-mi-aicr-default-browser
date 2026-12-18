package moe.xldw.mibrowserredirector;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public final class UrlExtractorTest {
    @Test
    public void acceptsDirectHttpsUrl() {
        assertEquals("https://example.com/a?b=1", UrlExtractor.extract("https://example.com/a?b=1"));
    }

    @Test
    public void acceptsDirectHttpUrl() {
        assertEquals("http://example.com", UrlExtractor.extract("http://example.com"));
    }

    @Test
    public void acceptsUnicodeInternationalizedDomainName() {
        String url = "https://例子.测试/path";

        assertEquals(url, UrlExtractor.extract(url));
        assertEquals("例子.测试", UrlExtractor.displayHost(url));
    }

    @Test
    public void rejectsMalformedInternationalizedDomainName() {
        assertNull(UrlExtractor.extract("https://例子..测试/path"));
    }

    @Test
    public void acceptsValidPortsWithoutChangingTheUrl() {
        for (String url : new String[] {"https://example.com:1/", "https://例子.测试:65535/",
                "http://[::1]/", "http://[::1]:8080/"}) {
            assertEquals(url, UrlExtractor.extract(url));
        }
    }

    @Test
    public void rejectsInvalidPortsForAllHostTypes() {
        for (String host : new String[] {"example.com", "例子.测试", "[::1]"}) {
            for (String port : new String[] {"65536", "999999999999", "0", "", "abc", "１２"}) {
                String url = "https://" + host + ":" + port + "/";
                assertNull(url, UrlExtractor.extract(url));
            }
        }
    }

    @Test
    public void invalidHttpPortDoesNotTurnAQueryIntoAWrapper() {
        assertNull(UrlExtractor.extract("https://example.com:65536/?url=https%3A%2F%2Fexample.org"));
    }

    @Test
    public void extractsEncodedUrlFromMiBrowserWrapper() {
        assertEquals(
                "https://example.com/path?q=hello",
                UrlExtractor.extract("mibrowser://open?url=https%3A%2F%2Fexample.com%2Fpath%3Fq%3Dhello")
        );
    }

    @Test
    public void extractsNestedRedirect() {
        assertEquals(
                "https://example.org/final",
                UrlExtractor.extract("mibrowser://open?target=mibrowser%3A%2F%2Fnext%3Furl%3Dhttps%253A%252F%252Fexample.org%252Ffinal")
        );
    }

    @Test
    public void decodesWholeEncodedUrlsAndWrappersOneLayerAtATime() {
        assertEquals("https://example.com/a%2Fb?q=a%26b",
                UrlExtractor.extract("https%3A%2F%2Fexample.com%2Fa%252Fb%3Fq%3Da%2526b"));
        assertEquals("https://example.com/",
                UrlExtractor.extract("mibrowser%3A%2F%2Fopen%3Furl%3Dhttps%253A%252F%252Fexample.com%252F"));
    }

    @Test
    public void encodedSeparatorsInOtherValuesDoNotCreateWrapperParameters() {
        assertNull(UrlExtractor.extract(
                "mibrowser://search?keyword=abc%26url%3Dhttps%3A%2F%2Fexample.com%2F"));
        assertNull(UrlExtractor.extract(
                "mibrowser://open?target=mibrowser%3A%2F%2Fsearch%3Fkeyword%3Dabc"
                        + "%2526url%253Dhttps%253A%252F%252Fexample.com"));
        assertNull(UrlExtractor.extract(
                "mibrowser://open?target=mibrowser://search?keyword=abc%26url%3Dhttps%3A%2F%2Fexample.com"));
    }

    @Test
    public void preservesEscapesAndPlusSignsInAnAlreadyStructuredTarget() {
        String url = "https://example.com/a%2Fb?q=a+b%26c";
        assertEquals(url, UrlExtractor.extract("mibrowser://open?url=" + url));
    }

    @Test
    public void encodedQuestionMarkInAPathDoesNotCreateAQuery() {
        assertNull(UrlExtractor.extract("mibrowser://open/path%3Furl%3Dhttps%3A%2F%2Fexample.com"));
    }

    @Test
    public void rejectsDangerousSchemes() {
        assertNull(UrlExtractor.extract("intent://example.com/#Intent;scheme=https;end"));
        assertNull(UrlExtractor.extract("javascript:alert(1)"));
        assertNull(UrlExtractor.extract("file:///data/local/tmp/a"));
    }

    @Test
    public void rejectsMissingHostAndRandomText() {
        assertNull(UrlExtractor.extract("https:///missing-host"));
        assertNull(UrlExtractor.extract("not a url"));
    }

    @Test
    public void onlyUsesKnownWrapperKeys() {
        assertNull(UrlExtractor.extract("mibrowser://open?token=https%3A%2F%2Fexample.com"));
    }
}
