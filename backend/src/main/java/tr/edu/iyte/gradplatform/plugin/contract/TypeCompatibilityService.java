package tr.edu.iyte.gradplatform.plugin.contract;

import org.springframework.stereotype.Service;

import tr.edu.iyte.gradplatform.model.DataType;

@Service
public class TypeCompatibilityService {

    public boolean isCompatible(DataType source, DataType target) {
        return source != null && source == target;
    }
}
