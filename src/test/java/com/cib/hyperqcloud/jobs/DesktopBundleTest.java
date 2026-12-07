package com.cib.hyperqcloud.jobs;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import static org.assertj.core.api.Assertions.*;

// The default analyzer paths must point into the copied desktop package (scripts/update-desktop.ps1).
class DesktopBundleTest {
    @Test void defaultExecutablesAndTheirReportClisExistInTheDesktopFolder() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties properties = yaml.getObject();
        for (String[] product : new String[][] {
                {"app.stress-executable", "STRESS_EXECUTABLE", "HyperQReportCli.exe", "Analyzer Stress"},
                {"app.rest-executable", "REST_EXECUTABLE", "HyperQReportRestCli.exe", "Analyzer Rest"}}) {
            String value = properties.getProperty(product[0]);
            String prefix = "${" + product[1] + ":";
            assertThat(value).startsWith(prefix).endsWith("}");
            Path executable = Path.of(value.substring(prefix.length(), value.length() - 1)).normalize();
            assertThat(executable.startsWith(Path.of("HyperQDesktop", product[3], "bin"))).as(value).isTrue();
            assertThat(executable).isRegularFile();
            assertThat(executable.resolveSibling(product[2])).isRegularFile();
            assertThat(executable.resolveSibling("Resources/Resources.cn.lang")).isRegularFile();
            // BSPAppSettings reads ../Config/bsp.properties relative to the executable.
            assertThat(executable.getParent().resolveSibling("Config/bsp.properties")).isRegularFile();
            assertThat(Files.isDirectory(Path.of("HyperQDesktop", "System"))).isTrue();
        }
    }
}
