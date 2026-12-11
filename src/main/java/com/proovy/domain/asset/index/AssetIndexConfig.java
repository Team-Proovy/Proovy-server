package com.proovy.domain.asset.index;

import com.proovy.global.infra.brain.BrainIndexClient;
import com.proovy.global.infra.gcs.GcsService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

@Configuration
@EnableConfigurationProperties(AssetIndexProperties.class)
public class AssetIndexConfig {

    @Bean
    public AssetIndexGrantProvider assetIndexGrantProvider(
            JdbcTemplate jdbcTemplate,
            GcsService gcsService,
            AssetIndexProperties properties) {
        return new StorageBackedAssetIndexGrantProvider(jdbcTemplate, gcsService, properties.grantTtlMinutes());
    }

    @Bean
    public AssetIndexWorker assetIndexWorker(
            AssetIndexJobStore jobStore,
            AssetIndexGrantProvider grantProvider,
            AssetIndexCoordinationService coordinationService,
            ObjectProvider<BrainIndexClient> brainIndexClientProvider,
            AssetIndexProperties properties) {
        return new AssetIndexWorker(
                jobStore,
                grantProvider,
                coordinationService,
                brainIndexClientProvider,
                properties);
    }
}
