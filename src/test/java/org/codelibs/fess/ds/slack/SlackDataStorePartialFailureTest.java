/*
 * Copyright 2012-2025 CodeLibs Project and the Others.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific language
 * governing permissions and limitations under the License.
 */
package org.codelibs.fess.ds.slack;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.codelibs.fess.app.service.FailureUrlService;
import org.codelibs.fess.entity.DataStoreParams;
import org.codelibs.fess.exception.DataStoreException;
import org.codelibs.fess.helper.CrawlerStatsHelper;
import org.codelibs.fess.helper.PermissionHelper;
import org.codelibs.fess.helper.SystemHelper;
import org.codelibs.fess.opensearch.config.exentity.CrawlingConfig;
import org.codelibs.fess.opensearch.config.exentity.DataConfig;
import org.codelibs.fess.opensearch.config.exentity.FailureUrl;
import org.codelibs.fess.util.ComponentUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

/**
 * An error which costs one channel, thread or page must not cost the rest, and must still make the crawl
 * fail so that Fess does not delete the documents of the previous crawls.
 */
public class SlackDataStorePartialFailureTest extends UnitDsTestCase {

    private static final String ERROR = "{\"ok\":false,\"error\":\"access_denied\"}";

    private SlackApiMockServer server;

    private final List<String> failureUrls = new ArrayList<>();

    private final TestIndexUpdateCallback callback = new TestIndexUpdateCallback();

    @Override
    public void setUp(final TestInfo testInfo) throws Exception {
        super.setUp(testInfo);
        server = new SlackApiMockServer();
        server.start();

        final SystemHelper helper = new SystemHelper();
        ComponentUtil.register(helper, "systemHelper");
        ComponentUtil.register(new PermissionHelper() {
            {
                this.systemHelper = helper;
            }
        }, "permissionHelper");
        final CrawlerStatsHelper crawlerStatsHelper = new CrawlerStatsHelper();
        crawlerStatsHelper.init();
        ComponentUtil.register(crawlerStatsHelper, "crawlerStatsHelper");
        ComponentUtil.register(new FailureUrlService() {
            @Override
            public FailureUrl store(final CrawlingConfig crawlingConfig, final String errorName, final String url, final Throwable e) {
                failureUrls.add(url);
                return null;
            }
        }, FailureUrlService.class.getCanonicalName());
    }

    @Override
    public void tearDown(final TestInfo testInfo) throws Exception {
        server.stop();
        super.tearDown(testInfo);
    }

    @Test
    public void test_historyError_otherChannelsAreIndexedAndTheCrawlFails() {
        enqueueChannels("", "C1", "C2");
        enqueue("conversations.history", ERROR);
        enqueue("conversations.history", history(message("second", "2.000100")));

        assertThrows(DataStoreException.class, () -> crawl(new DataStoreParams()));

        assertEquals(List.of("second"), indexedTexts());
        assertEquals(List.of("C1"), failureUrls);
    }

    @Test
    public void test_repliesError_otherMessagesAreIndexedAndTheCrawlFails() {
        enqueueChannels("", "C1");
        enqueue("conversations.history", history(threadParent("parent", "1.000100"), message("later", "1.000200")));
        enqueue("conversations.replies", ERROR);

        assertThrows(DataStoreException.class, () -> crawl(new DataStoreParams()));

        assertEquals(List.of("parent", "later"), indexedTexts());
        assertEquals(List.of("C1/1.000100"), failureUrls);
    }

    @Test
    public void test_filesError_otherChannelsAreIndexedAndTheCrawlFails() {
        enqueueChannels("", "C1", "C2");
        enqueue("conversations.history", history(message("first", "1.000100")));
        enqueue("conversations.history", history(message("second", "2.000100")));
        enqueue("files.list", ERROR);
        enqueue("files.list", "{\"ok\":true,\"files\":[],\"paging\":{\"pages\":1}}");
        final DataStoreParams paramMap = new DataStoreParams();
        paramMap.put("file_crawl", "true");

        assertThrows(DataStoreException.class, () -> crawl(paramMap));

        assertEquals(List.of("first", "second"), indexedTexts());
        assertEquals(List.of("C1/files"), failureUrls);
    }

    @Test
    public void test_channelListError_listedChannelsAreIndexedAndTheCrawlFails() {
        enqueueChannels("next", "C1");
        enqueue("conversations.list", ERROR);
        enqueue("conversations.history", history(message("first", "1.000100")));

        assertThrows(DataStoreException.class, () -> crawl(new DataStoreParams()));

        assertEquals(List.of("first"), indexedTexts());
        assertEquals(List.of("conversations.list"), failureUrls);
    }

    @Test
    public void test_unknownConfiguredChannel_otherChannelsAreIndexedAndTheCrawlFails() {
        enqueueChannels("", "C1");
        enqueue("conversations.info", "{\"ok\":false,\"error\":\"channel_not_found\"}");
        enqueue("conversations.history", history(message("first", "1.000100")));
        final DataStoreParams paramMap = new DataStoreParams();
        paramMap.put("channels", "missing,C1");

        assertThrows(DataStoreException.class, () -> crawl(paramMap));

        assertEquals(List.of("first"), indexedTexts());
        assertEquals(List.of("missing"), failureUrls);
    }

    @Test
    public void test_membersError_otherChannelsAreIndexedAndTheCrawlFails() {
        enqueue("conversations.list", "{\"ok\":true,\"channels\":[{\"id\":\"C1\",\"name\":\"C1\",\"is_private\":true},"
                + "{\"id\":\"C2\",\"name\":\"C2\"}]," + "\"response_metadata\":{\"next_cursor\":\"\"}}");
        enqueue("conversations.members", ERROR);
        enqueue("conversations.history", history(message("second", "2.000100")));
        final DataStoreParams paramMap = new DataStoreParams();
        paramMap.put("permission_sync", "true");
        paramMap.put("include_private", "true");

        assertThrows(DataStoreException.class, () -> crawl(paramMap));

        assertEquals(List.of("second"), indexedTexts());
        assertEquals(List.of("C1/C1"), failureUrls);
    }

    /** The bot is not a member of every public channel which conversations.list returns. */
    @Test
    public void test_notInChannel_isNotAFailure() {
        enqueueChannels("", "C1", "C2");
        enqueue("conversations.history", "{\"ok\":false,\"error\":\"not_in_channel\"}");
        enqueue("conversations.history", history(message("second", "2.000100")));

        crawl(new DataStoreParams());

        assertEquals(List.of("second"), indexedTexts());
        assertEquals(List.of(), failureUrls);
    }

    private void crawl(final DataStoreParams paramMap) {
        paramMap.put("token", "xoxb-test");
        new SlackDataStore().storeData(new DataConfig(), callback, paramMap, Map.of("content", "message"), new HashMap<>());
    }

    private List<Object> indexedTexts() {
        return callback.getDataMaps()
                .stream()
                .map(dataMap -> ((Map<?, ?>) dataMap.get("content")).get("text"))
                .collect(Collectors.toList());
    }

    private void enqueue(final String method, final String body) {
        server.enqueue("/api/" + method, SlackApiMockServer.json(body));
    }

    private void enqueueChannels(final String nextCursor, final String... ids) {
        final String channels =
                Arrays.stream(ids).map(id -> "{\"id\":\"" + id + "\",\"name\":\"" + id + "\"}").collect(Collectors.joining(",", "[", "]"));
        enqueue("conversations.list",
                "{\"ok\":true,\"channels\":" + channels + ",\"response_metadata\":{\"next_cursor\":\"" + nextCursor + "\"}}");
    }

    private static String history(final String... messages) {
        return "{\"ok\":true,\"messages\":[" + String.join(",", messages) + "],\"has_more\":false}";
    }

    private static String message(final String text, final String ts) {
        return "{\"text\":\"" + text + "\",\"ts\":\"" + ts + "\",\"permalink\":\"https://example.slack.com/archives/" + ts + "\"}";
    }

    private static String threadParent(final String text, final String ts) {
        return "{\"thread_ts\":\"" + ts + "\"," + message(text, ts).substring(1);
    }
}
