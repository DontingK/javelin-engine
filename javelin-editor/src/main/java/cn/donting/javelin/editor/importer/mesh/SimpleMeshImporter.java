package cn.donting.javelin.editor.importer.mesh;

import cn.donting.javelin.core.render.mesh.Mesh;
import cn.donting.javelin.core.serialize.binary.BinaryExporter;
import cn.donting.javelin.rhi.types.PrimitiveTopology;
import cn.donting.javelin.editor.importer.AssetImporter;
import cn.donting.javelin.editor.importer.ImportSettings;
import cn.donting.javelin.editor.importer.ImportTask;
import cn.donting.javelin.editor.meta.AssetMeta;
import cn.donting.javelin.editor.plugin.EditorLang;
import cn.donting.javelin.editor.project.Project;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 简单网格导入器
 *
 * <p>解析自定义文本格式（.smesh），支持 [POSITION]、[UV]、[INDEX]、[NORMAL]、
 * [TOPOLOGY]、[SUBMESH0]/[SUBMESH1]… 段，生成 {@link Mesh}（[TOPOLOGY] 值 =
 * PrimitiveTopology 枚举名，如 TRIANGLE_LIST，缺省同默认；[SUBMESH_N] 每段一个
 * 子网格索引列表，序号从 0 连续递增，与 [INDEX] 互斥，缺省 = 单一隐式全量）。</p>
 *
 * <p><b>格式示例：</b></p>
 * <pre>
 * [POSITION]
 * 0,0,0
 * 1,0,0
 * 0,1,0
 * [UV]
 * 0,0
 * 1,0
 * 0,1
 * [INDEX]
 * 0,1,2
 * [NORMAL]
 * 0,0,1
 * 0,0,1
 * 0,0,1
 * [TOPOLOGY]
 * TRIANGLE_LIST
 * </pre>
 *
 * @author Javelin Engine Team
 * @since 1.0.0
 */
public class SimpleMeshImporter implements AssetImporter {

    private static final Logger LOGGER = LoggerFactory.getLogger(SimpleMeshImporter.class);

    private static final List<String> SUPPORTED_EXTENSIONS = List.of(".smesh");

    @Override
    public String getName() {
        return "SimpleMeshImporter";
    }

    @Override
    public List<String> getSupportedExtensions() {
        return SUPPORTED_EXTENSIONS;
    }

    @Override
    public ImportSettings createDefaultSettings(File file) {
        return new SimpleMeshImportSettings();
    }

    @Override
    public boolean importAsset(ImportTask task, Project project) throws Exception {
        File sourceFile = task.getSourceFile();

        try (BufferedReader reader = Files.newBufferedReader(sourceFile.toPath())) {
            // 逐段收集数据，无装箱
            FloatArray positions = new FloatArray();
            FloatArray normals = new FloatArray();
            FloatArray uvs = new FloatArray();
            IntArray indices = new IntArray();
            List<IntArray> submeshes = new ArrayList<>();

            String currentSection = "NONE";
            String topologyName = null;
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) {
                    continue;
                }

                // 段切换：读到 [SECTION_NAME]
                if (line.startsWith("[") && line.endsWith("]")) {
                    String section = line.substring(1, line.length() - 1).trim().toUpperCase();
                    if (section.startsWith("SUBMESH")) {
                        // 子网格段 [SUBMESH0]/[SUBMESH1]…：序号从 0 连续递增（显性化，红线 15）
                        int index;
                        try {
                            index = Integer.parseInt(section.substring("SUBMESH".length()));
                        } catch (NumberFormatException e) {
                            task.setErrorMessage(EditorLang.text("import.mesh.badSubmeshName", line));
                            return false;
                        }
                        if (index != submeshes.size()) {
                            task.setErrorMessage(EditorLang.text("import.mesh.submeshNotSequential",
                                    line, submeshes.size()));
                            return false;
                        }
                        submeshes.add(new IntArray());
                        currentSection = "SUBMESH";
                        continue;
                    }
                    currentSection = section;
                    continue;
                }

                // 根据当前段解析数据行
                switch (currentSection) {
                    case "POSITION" -> parseFloatLine(line, positions, 3);
                    case "NORMAL" -> parseFloatLine(line, normals, 3);
                    case "UV" -> parseFloatLine(line, uvs, 2);
                    case "INDEX" -> parseIntLine(line, indices);
                    case "SUBMESH" -> parseIntLine(line, submeshes.get(submeshes.size() - 1));
                    case "TOPOLOGY" -> topologyName = line.toUpperCase();
                    default -> {
                        // 未识别段，忽略
                    }
                }
            }

            // 校验必需段
            if (positions.size == 0) {
                task.setErrorMessage(EditorLang.text("import.mesh.missingPosition"));
                return false;
            }

            // [INDEX] 与 [SUBMESH_N] 互斥（显性化，红线 15）：两种索引来源不可同现
            if (indices.size > 0 && !submeshes.isEmpty()) {
                task.setErrorMessage(EditorLang.text("import.mesh.indexSubmeshExclusive"));
                return false;
            }

            int vertexCount = positions.size / 3;

            // 校验数量一致性
            if (normals.size > 0 && normals.size / 3 != vertexCount) {
                task.setErrorMessage(EditorLang.text("import.mesh.normalCountMismatch",
                        vertexCount, normals.size / 3));
                return false;
            }
            if (uvs.size > 0 && uvs.size / 2 != vertexCount) {
                task.setErrorMessage(EditorLang.text("import.mesh.uvCountMismatch",
                        vertexCount, uvs.size / 2));
                return false;
            }


            // 装配 Mesh（给哪些段就有哪些属性，数据驱动——Mesh 2.2）
            Mesh mesh = new Mesh();
            mesh.setPositions(positions.toArray());
            if (normals.size > 0) {
                mesh.setNormals(normals.toArray());
            }
            if (uvs.size > 0) {
                mesh.setUVs(uvs.toArray());
            }
            if (!submeshes.isEmpty()) {
                // 子网格装配（2026-10-29 拍板）：逐段转数组，空段显性化
                List<int[]> subArrays = new ArrayList<>(submeshes.size());
                for (IntArray sub : submeshes) {
                    if (sub.size == 0) {
                        task.setErrorMessage(EditorLang.text("import.mesh.submeshIndexEmpty",
                                subArrays.size()));
                        return false;
                    }
                    subArrays.add(sub.toArray());
                }
                mesh.setSubmeshes(subArrays);
            } else if (indices.size > 0) {
                mesh.setIndices(indices.toArray());
            }
            if (topologyName != null) {
                // 拓扑值 = PrimitiveTopology 枚举名（TRIANGLE_LIST / TRIANGLE_STRIP / ...）
                try {
                    mesh.setTopology(PrimitiveTopology.valueOf(topologyName));
                } catch (IllegalArgumentException e) {
                    task.setErrorMessage(EditorLang.text("import.mesh.badTopology", topologyName));
                    return false;
                }
            }

            // Lumen Mesh Cards（Engine_Lumen_Plan §9.3/U1，P-E=C）：导入期算好随产物落盘。
            // 构建失败置 null 不阻断导入（warn 显性化——薄板/镂空/无三角形属正常缺失态，
            // 消费侧 hit lighting 回退）；非 TRIANGLE_LIST 同口径跳过
            try {
                if (mesh.getTopology() == PrimitiveTopology.TRIANGLE_LIST
                        && mesh.getSubmeshCount() > 0
                        && mesh.getSubmeshIndexCount(0) >= 3) {
                    mesh.recalculateCards();
                }
            } catch (RuntimeException e) {
                LOGGER.warn("Mesh Cards 构建失败（card 置空，消费侧 hit lighting 回退）: {} — {}",
                        sourceFile.getName(), e.getMessage());
            }

            // 落盘：guid 真值=伴生 .meta（2026-10-29 拍板——guid 头只剩 src 下
            // .java 专属）；产物路径与 meta guid 同源（文件名/内容/index 三者一致）
            AssetMeta meta = task.getMeta();
            String guid = meta != null ? meta.getGuid() : null;
            if (guid == null || guid.isEmpty()) {
                task.setErrorMessage(EditorLang.text("import.mesh.metaGuidMissing",
                        sourceFile.getName()));
                return false;
            }
            // 产物自描述 guid（2026-10-04 拍板，与 ShaderImporter 同款）：Mesh.write
            // 调 super 内嵌——加载实例自带 guid，字段引用序列化走对象 guid 分流
            mesh.setGuid(guid);
            File libraryDir = project.getLibrary();
            if (!libraryDir.exists()) {
                libraryDir.mkdirs();
            }
            File outputFile = new File(libraryDir, guid + EXTENSION);
            new BinaryExporter(outputFile).export(mesh);

            LOGGER.info("简单网格导入成功: {} -> {} (顶点数={})",
                    sourceFile.getName(), outputFile.getName(), vertexCount);
            return true;

        } catch (IOException e) {
            LOGGER.error("读取简单网格文件失败: {}", sourceFile.getName(), e);
            task.setErrorMessage(EditorLang.text("import.mesh.readFailed", e.getMessage()));
            return false;
        } catch (NumberFormatException e) {
            LOGGER.error("解析简单网格数据失败: {}", sourceFile.getName(), e);
            task.setErrorMessage(EditorLang.text("import.mesh.badFormat", e.getMessage()));
            return false;
        }
    }

    /**
     * 解析一行 float 数据，无 split 分配
     *
     * @param line          数据行
     * @param target        目标数组
     * @param expectedCount 期望的 float 数量
     */
    private void parseFloatLine(String line, FloatArray target, int expectedCount) {
        int last = 0;
        int count = 0;
        for (int i = 0; i <= line.length(); i++) {
            if (i == line.length() || line.charAt(i) == ',') {
                String val = line.substring(last, i).trim();
                if (!val.isEmpty()) {
                    target.add(Float.parseFloat(val));
                    count++;
                }
                last = i + 1;
            }
        }
        if (count != expectedCount) {
            throw new NumberFormatException(
                    EditorLang.text("import.mesh.rowFormatWrong", expectedCount, count, line));
        }
    }

    /**
     * 解析一行 int 数据，无 split 分配
     *
     * @param line   数据行
     * @param target 目标数组
     */
    private void parseIntLine(String line, IntArray target) {
        int last = 0;
        for (int i = 0; i <= line.length(); i++) {
            if (i == line.length() || line.charAt(i) == ',') {
                String val = line.substring(last, i).trim();
                if (!val.isEmpty()) {
                    target.add(Integer.parseInt(val));
                }
                last = i + 1;
            }
        }
    }

    /**
     * float 动态数组（无装箱）
     */
    private static class FloatArray {
        float[] data = new float[1024];
        int size = 0;

        void add(float v) {
            if (size >= data.length) {
                data = Arrays.copyOf(data, data.length * 2);
            }
            data[size++] = v;
        }

        float[] toArray() {
            return Arrays.copyOf(data, size);
        }
    }

    /**
     * int 动态数组（无装箱）
     */
    private static class IntArray {
        int[] data = new int[1024];
        int size = 0;

        void add(int v) {
            if (size >= data.length) {
                data = Arrays.copyOf(data, data.length * 2);
            }
            data[size++] = v;
        }

        int[] toArray() {
            return Arrays.copyOf(data, size);
        }
    }
}
