package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.hierachical.NodeCleaner;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.iris.IGetIrisVoxyPipelineData;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData;
import net.irisshaders.iris.Iris;

import java.util.function.BooleanSupplier;

public class RenderPipelineFactory {
    public static IrisVoxyRenderPipelineData currentShaderData() {
        return IrisUtil.IRIS_INSTALLED && IrisUtil.SHADER_SUPPORT ? irisShaderData() : null;
    }

    private static IrisVoxyRenderPipelineData irisShaderData() {
        var irisPipe = Iris.getPipelineManager().getPipelineNullable();
        if (irisPipe instanceof IGetIrisVoxyPipelineData getVoxyPipeData) {
            return getVoxyPipeData.voxy$getPipelineData();
        }
        return null;
    }

    public static AbstractRenderPipeline createPipeline(RenderProperties properties, IrisVoxyRenderPipelineData shaderData,
                                                       AsyncNodeManager nodeManager, NodeCleaner nodeCleaner,
                                                       HierarchicalOcclusionTraverser traversal, BooleanSupplier frexSupplier) {
        if (shaderData != null) {
            return new IrisVoxyRenderPipeline(properties, shaderData, nodeManager, nodeCleaner, traversal, frexSupplier);
        }
        return new NormalRenderPipeline(properties, nodeManager, nodeCleaner, traversal, frexSupplier);
    }
}
